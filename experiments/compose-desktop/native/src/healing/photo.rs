use std::ffi::{CString, c_char, c_int};
use std::path::Path;
use std::ptr;

use anyhow::{Context, Result, ensure};
use half::f16;
use rayon::prelude::*;
use serde::{Deserialize, Serialize};

use super::{HealingStroke, MAX_STROKE_PIXELS, Mark, brush_marks, mapped_points, read_points};
use crate::denoise::{DenoiseRequest, DenoisedFrame};
use crate::raw::{RawFrame, ffi_result, ffi_string};
use crate::recipe::Edit;
use crate::source_coordinates::SourceCoordinates;

const MAX_PATCH_PIXELS: usize = 2 * MAX_STROKE_PIXELS;
const MAX_SHIFT: u32 = 64;
const DEFAULT_FEATHER: f32 = 0.35;

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub(super) struct PhotoPatch {
    name: String,
    frame: [u32; 2],
    origin: [u32; 2],
    size: [u32; 2],
    travel: [u32; 2],
    pub(super) feather: f32,
    #[serde(serialize_with = "encode_pixels", deserialize_with = "decode_pixels")]
    pixels: Vec<[f16; 4]>,
}

fn encode_pixels<S: serde::Serializer>(
    pixels: &[[f16; 4]],
    serializer: S,
) -> Result<S::Ok, S::Error> {
    serializer.serialize_str(&base64::encode(bytemuck::cast_slice::<_, u8>(pixels)))
}

fn decode_pixels<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Vec<[f16; 4]>, D::Error> {
    use serde::de::Error;
    let encoded = String::deserialize(deserializer)?;
    if encoded.len() > (MAX_PATCH_PIXELS * 8).div_ceil(3) * 4 {
        return Err(D::Error::custom("The photo patch is too large."));
    }
    let bytes = base64::decode(encoded).map_err(D::Error::custom)?;
    let (pixels, remainder) = bytes.as_chunks::<8>();
    if !remainder.is_empty() {
        return Err(D::Error::custom("Incomplete photo patch pixels."));
    }
    Ok(pixels
        .iter()
        .map(|p| bytemuck::pod_read_unaligned(p))
        .collect())
}

impl PhotoPatch {
    fn capture(
        source: &DenoisedFrame,
        name: String,
        points: &[[f32; 2]],
        radius: f32,
    ) -> Result<Self> {
        let frame = [source.width, source.height];
        let marks = brush_marks(points, radius, frame[0], frame[1], 0.0)?;
        ensure!(!marks.is_empty(), "Paint inside the photo.");
        let mut low = frame;
        let mut high = [0; 2];
        for mark in marks {
            for (i, v) in [mark.x, mark.y].into_iter().enumerate() {
                low[i] = low[i].min(v);
                high[i] = high[i].max(v + 1);
            }
        }
        let travel = [0, 1].map(|i| MAX_SHIFT.min(low[i]).min(frame[i] - high[i]));
        let origin = [0, 1].map(|i| low[i] - travel[i]);
        let size = [0, 1].map(|i| high[i] + travel[i] - origin[i]);
        let count = size[0] as usize * size[1] as usize;
        ensure!(
            count <= MAX_PATCH_PIXELS,
            "Use a separate stroke for each area to copy."
        );
        let mut pixels = Vec::with_capacity(count);
        for y in origin[1]..origin[1] + size[1] {
            let start = (y * source.width + origin[0]) as usize;
            pixels.extend_from_slice(&source.rgba[start..start + size[0] as usize]);
        }
        Ok(Self {
            name,
            frame,
            origin,
            size,
            travel,
            feather: DEFAULT_FEATHER,
            pixels,
        })
    }

    pub(super) fn validate(&self, offset: [f32; 2]) -> Result<()> {
        ensure!(
            !self.name.is_empty()
                && !self.name.contains(['/', '\\', '\0'])
                && (0.0..=1.0).contains(&self.feather)
                && self.pixels.len() <= MAX_PATCH_PIXELS
                && u64::from(self.size[0]) * u64::from(self.size[1]) == self.pixels.len() as u64
                && (0..2).all(|i| {
                    self.travel[i] <= MAX_SHIFT
                        && self.size[i] > 2 * self.travel[i]
                        && self.origin[i]
                            .checked_add(self.size[i])
                            .is_some_and(|end| end <= self.frame[i])
                        && (offset[i] * self.frame[i] as f32).round().abs() <= self.travel[i] as f32
                })
                && self.pixels.iter().flatten().all(|c| c.is_finite()),
            "Invalid source photo patch."
        );
        Ok(())
    }

    pub(super) fn render(
        &self,
        output: [u32; 2],
        original_size: [u32; 2],
        offset: [f32; 2],
        marks: Vec<Mark>,
        read: impl Fn(u32, u32) -> [f32; 4] + Sync,
    ) -> Result<Vec<(Mark, [f32; 4])>> {
        ensure!(
            original_size == self.frame && (0..2).all(|i| output[i] <= self.frame[i]),
            "The original photo dimensions have changed since this area was copied."
        );
        let shift = [0, 1]
            .map(|i| (offset[i] * self.frame[i] as f32).round() as i64 - i64::from(self.origin[i]));
        let span = |i: usize, p: u32| {
            let edge = |v: u32| {
                let x = u64::from(v) * u64::from(self.frame[i]) / u64::from(output[i]);
                (x as i64 + shift[i]).clamp(0, i64::from(self.size[i])) as usize
            };
            edge(p)..edge(p + 1)
        };
        Ok(marks
            .into_par_iter()
            .map(|mark| {
                let mut dest = read(mark.x, mark.y);
                let xs = span(0, mark.x);
                let ys = span(1, mark.y);
                let count = xs.len() * ys.len();
                if count > 0 {
                    let weight = f32::from(mark.opacity) / (255.0 * count as f32);
                    let mut coverage = 0.0;
                    let mut delta = [0.0; 3];
                    for y in ys {
                        for x in xs.clone() {
                            let src = self.pixels[y * self.size[0] as usize + x].map(f16::to_f32);
                            let alpha = src[3].clamp(0.0, 1.0);
                            coverage += alpha;
                            for c in 0..3 {
                                delta[c] += (src[c] - dest[c]) * alpha;
                            }
                        }
                    }
                    dest[3] += (1.0 - dest[3]) * (coverage * weight).min(1.0);
                    if dest[3] > 0.0 {
                        for c in 0..3 {
                            dest[c] += delta[c] * (weight / dest[3]);
                        }
                    }
                }
                (mark, dest)
            })
            .collect())
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn heal_load_photo(
    path: *const c_char,
    target: *const RawFrame,
    width: u32,
    height: u32,
    edit: *const f32,
    edit_length: usize,
    preview_limit: u32,
    prefer_gpu: c_int,
    request: &DenoiseRequest,
) -> *mut DenoisedFrame {
    ffi_result(ptr::null_mut(), || {
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length),
            "Invalid target edit."
        );
        let edit = unsafe { Edit::read_wire(edit, edit_length) }?;
        let color = unsafe { target.as_ref() }.map(|raw| raw.color);
        let frame = request.develop(
            Path::new(unsafe { ffi_string(path)? }),
            edit.bm3d,
            edit.raw_options().lens_ca,
            prefer_gpu != 0,
            preview_limit,
            Some(([width, height], color)),
        )?;
        Ok(Box::into_raw(Box::new(frame)))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn heal_copy_displayed(
    source: *const DenoisedFrame,
    name: *const c_char,
    points: *const [f32; 2],
    count: usize,
    radius: f32,
    edit: *const f32,
    edit_length: usize,
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        let source = unsafe { source.as_ref() }.context("Select a source photo.")?;
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length) && !output.is_null(),
            "Invalid photo brush parameters."
        );
        let edit = unsafe { Edit::read_wire(edit, edit_length) }?;
        let coords = SourceCoordinates::new(
            source.width,
            source.height,
            edit,
            source.color.and_then(|c| c.lens),
        );
        let points = mapped_points(coords, unsafe { read_points(points, count)? }, radius)?;
        let name = unsafe { ffi_string(name)? }.to_owned();
        let photo = PhotoPatch::capture(source, name, &points, radius)?;
        let stroke = HealingStroke {
            points,
            radius,
            offset: [0.0; 2],
            photo: Some(photo),
        };
        stroke.validate()?;
        unsafe { *output = CString::new(serde_json::to_vec(&stroke)?)?.into_raw() };
        Ok(0)
    })
}
