use std::path::Path;

use anyhow::{Context, Result, ensure};
use image::{Rgb, RgbImage, codecs::jpeg::JpegEncoder, imageops};
use ort::{session::Session, value::TensorRef};

use crate::{
    export_metadata::is_cr3,
    photo_models, raw,
    semantic::{
        provider::{InferenceContext, Options},
        raster_thumbnail,
    },
    thumbnail::ThumbnailRenderer,
};

const INPUT: usize = 640;
const PATCH: usize = 112;
const ANCHORS: [[f32; 2]; 5] = [
    [38.2946, 51.6963],
    [73.5318, 51.5014],
    [56.0252, 71.7366],
    [41.5493, 92.3655],
    [70.7299, 92.2041],
];

pub(crate) type Vector = [f32; 128];

pub(crate) struct Face {
    pub bounds: [f32; 4],
    pub vector: Vector,
    pub thumbnail: Vec<u8>,
}

struct Proposal {
    center: [f32; 2],
    extent: [f32; 2],
    points: [[f32; 2]; 5],
    score: f32,
}

impl Proposal {
    fn overlaps(&self, other: &Self) -> bool {
        let overlap = |axis: usize| {
            let a = self.extent[axis];
            let b = other.extent[axis];
            let distance = (self.center[axis] - other.center[axis]).abs();
            ((a + b) * 0.5 - distance).clamp(0.0, a.min(b))
        };
        let area = |p: &Self| p.extent[0] * p.extent[1];
        overlap(0) * overlap(1) > 0.45 * area(self).min(area(other))
    }

    fn align(&self, source: &RgbImage) -> Option<RgbImage> {
        let mean = |p: &[[f32; 2]; 5]| -> [f32; 2] {
            std::array::from_fn(|i| p.iter().map(|point| point[i]).sum::<f32>() / 5.0)
        };
        let [cx, cy] = mean(&self.points);
        let [tx, ty] = mean(&ANCHORS);
        let (mut dot, mut cross, mut energy) = (0.0, 0.0, 0.0);
        for ([x, y], [u, v]) in self.points.iter().zip(ANCHORS) {
            let (x, y, u, v) = (x - cx, y - cy, u - tx, v - ty);
            dot += x * u + y * v;
            cross += x * v - y * u;
            energy += x * x + y * y;
        }
        let norm = dot * dot + cross * cross;
        if !norm.is_finite() || norm < 1.0 {
            return None;
        }
        let (a, b) = (dot * energy / norm, cross * energy / norm);
        Some(RgbImage::from_fn(PATCH as u32, PATCH as u32, |x, y| {
            let (u, v) = (x as f32 - tx, y as f32 - ty);
            imageops::interpolate_bilinear(source, cx + a * u + b * v, cy - b * u + a * v)
                .unwrap_or(Rgb([0; 3]))
        }))
    }
}

pub(crate) struct Recognizer {
    detector: Session,
    encoder: Session,
    raw: Option<ThumbnailRenderer>,
}

impl Recognizer {
    pub fn open(directory: &Path, runtime: &Path) -> Result<Self> {
        photo_models::verify(directory, photo_models::PEOPLE)?;
        let cpu = InferenceContext::open(runtime, Options::cpu())?;
        Ok(Self {
            detector: cpu.session(
                &directory.join("face_detection_yunet_2023mar.onnx"),
                "people-detection",
                None,
            )?,
            encoder: cpu.session(
                &directory.join("face_recognition_sface_2021dec.onnx"),
                "people-recognition",
                None,
            )?,
            raw: None,
        })
    }

    fn source(&mut self, path: &Path) -> Result<RgbImage> {
        if !is_cr3(path) {
            return raster_thumbnail(path);
        }
        if let Ok(preview) = raw::embedded_preview(path)
            && preview.width().max(preview.height()) >= 1024
        {
            return Ok(preview.into_rgb8());
        }
        if self.raw.is_none() {
            self.raw = Some(ThumbnailRenderer::for_series(2560)?);
        }
        self.raw.as_mut().unwrap().semantic_base(path)
    }

    pub fn analyze(&mut self, path: &Path) -> Result<Vec<Face>> {
        let source = self.source(path)?;
        let (w, h) = source.dimensions();
        let mut proposals = Vec::new();
        self.detect(&source, [0, 0, w, h], &mut proposals)?;
        if w.max(h) > 1024
            && (proposals.is_empty()
                || proposals
                    .iter()
                    .any(|p| p.extent[0] < w.max(h) as f32 * 0.12))
        {
            let (tw, th) = (w * 3 / 5, h * 3 / 5);
            for x in [0, w - tw] {
                for y in [0, h - th] {
                    self.detect(&source, [x, y, tw, th], &mut proposals)?;
                }
            }
        }
        proposals.sort_by(|a, b| b.score.total_cmp(&a.score));
        let mut selected: Vec<Proposal> = Vec::new();
        let mut faces = Vec::new();
        for p in proposals {
            if selected.iter().any(|other| p.overlaps(other)) {
                continue;
            }
            let Some(patch) = p.align(&source) else {
                continue;
            };
            let vector = self.embed(&patch)?;
            let mut thumbnail = Vec::new();
            JpegEncoder::new_with_quality(&mut thumbnail, 85).encode_image(&patch)?;
            let [cx, cy] = p.center;
            let [width, height] = p.extent;
            let bounds = [
                cx / w as f32,
                cy / h as f32,
                width / w as f32,
                height / h as f32,
            ];
            faces.push(Face {
                bounds,
                vector,
                thumbnail,
            });
            selected.push(p);
            if selected.len() >= 128 {
                break;
            }
        }
        Ok(faces)
    }

    fn detect(
        &mut self,
        source: &RgbImage,
        [left, top, w, h]: [u32; 4],
        proposals: &mut Vec<Proposal>,
    ) -> Result<()> {
        let scale = w.max(h) as f32 / INPUT as f32;
        let width = ((w as f32 / scale).round() as u32).max(1);
        let height = ((h as f32 / scale).round() as u32).max(1);
        let region = imageops::crop_imm(source, left, top, w, h);
        let resized = imageops::resize(&*region, width, height, imageops::FilterType::Triangle);
        let mut pixels = vec![0.0f32; 3 * INPUT * INPUT];
        for (x, y, pixel) in resized.enumerate_pixels() {
            for c in 0..3 {
                pixels[(c * INPUT + y as usize) * INPUT + x as usize] = pixel[2 - c] as f32;
            }
        }
        let out = self.detector.run(ort::inputs![TensorRef::from_array_view((
            [1, 3, INPUT, INPUT],
            pixels.as_slice()
        ))?])?;
        for stride in [8, 16, 32] {
            let cols = INPUT / stride;
            let tensor = |head: &str, channels: usize| -> Result<&[f32]> {
                let key = format!("{head}_{stride}");
                let (_, v) = out
                    .get(&key)
                    .context("Missing YuNet tensor.")?
                    .try_extract_tensor::<f32>()?;
                ensure!(v.len() == cols * cols * channels, "Invalid YuNet tensor.");
                Ok(v)
            };
            let class = tensor("cls", 1)?;
            let object = tensor("obj", 1)?;
            let boxes = tensor("bbox", 4)?;
            let landmarks = tensor("kps", 10)?;
            let step = stride as f32 * scale;
            for i in 0..class.len() {
                let score = (class[i].clamp(0.0, 1.0) * object[i].clamp(0.0, 1.0)).sqrt();
                if !score.is_finite() || score < 0.68 {
                    continue;
                }
                let origin = [(i % cols) as f32, (i / cols) as f32];
                let pos = |axis: usize, delta: f32| {
                    (origin[axis] + delta) * step + [left, top][axis] as f32
                };
                let center = std::array::from_fn(|d| pos(d, boxes[4 * i + d]));
                let extent: [f32; 2] = std::array::from_fn(|d| boxes[4 * i + 2 + d].exp() * step);
                if !(0.0..source.width() as f32).contains(&center[0])
                    || !(0.0..source.height() as f32).contains(&center[1])
                    || !extent.iter().all(|v| (20.0..=w.max(h) as f32).contains(v))
                {
                    continue;
                }
                let points = std::array::from_fn(|j| {
                    std::array::from_fn(|d| pos(d, landmarks[10 * i + 2 * j + d]))
                });
                proposals.push(Proposal {
                    center,
                    extent,
                    points,
                    score,
                });
            }
        }
        Ok(())
    }

    fn embed(&mut self, patch: &RgbImage) -> Result<Vector> {
        let input: Vec<f32> = (0..3)
            .flat_map(|c| patch.pixels().map(move |p| p[c] as f32))
            .collect();
        let out = self.encoder.run(ort::inputs![TensorRef::from_array_view((
            [1, 3, PATCH, PATCH],
            input.as_slice()
        ))?])?;
        let (_, v) = out[0].try_extract_tensor::<f32>()?;
        let norm = v.iter().map(|v| v * v).sum::<f32>().sqrt();
        ensure!(
            v.len() == 128 && norm.is_finite() && norm > 0.0,
            "Invalid SFace features."
        );
        Ok(std::array::from_fn(|i| v[i] / norm))
    }
}
