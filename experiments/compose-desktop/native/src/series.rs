use std::{
    ffi::{CString, c_char, c_int},
    path::{Path, PathBuf},
    ptr,
    sync::Mutex,
};

use anyhow::{Context, Result};
use image::{DynamicImage, RgbImage, codecs::jpeg::JpegEncoder, imageops};
use ort::session::Session;
use serde::Serialize;
use serde_json::json;

use crate::{
    photo_models,
    raw::{RawFrame, ffi_result, ffi_string},
    segmentation::{EsamSessions, esam3},
    semantic::provider::{InferenceContext, Options, Preference},
    thumbnail::ThumbnailRenderer,
};

#[allow(dead_code)]
#[path = "../../../../src-tauri/src/masks/face.rs"]
mod face;
#[path = "../../../../src-tauri/src/library/culling/quality.rs"]
mod quality;
use face::FittedFace;
use quality::{
    ANALYSIS_DIM, EYES_CLOSED_RATIO, FACE_DIM, exposure_metric, eye_focus, main_faces,
    normalized_focus, peak_focus,
};

struct Detector {
    directory: PathBuf,
    context: InferenceContext,
    sessions: Option<EsamSessions>,
    landmarks: Mutex<Session>,
}

impl Detector {
    fn open(directory: &Path, runtime: &Path, options: Options) -> Result<Self> {
        photo_models::verify(directory, photo_models::FACES)?;
        let context = InferenceContext::open(runtime, options)?;
        let cpu = InferenceContext::open(runtime, Options::cpu())?;
        let landmarks = cpu.session(
            &directory.join("mediapipe_face_landmarks.onnx"),
            "face-landmarks",
            None,
        )?;
        Ok(Self {
            directory: directory.to_owned(),
            context,
            sessions: None,
            landmarks: Mutex::new(landmarks),
        })
    }

    fn boxes(&mut self, image: &DynamicImage) -> Result<Vec<(f32, [f32; 4])>> {
        if self.sessions.is_none() {
            self.sessions = Some(EsamSessions::open(
                &self.context,
                &self.directory,
                "face",
                "efficientsam3_face_prompt.bin",
            )?);
        }
        let sessions = self.sessions.as_ref().unwrap();
        let features = esam3::run_esam3_image_encoder(image, &sessions.encoder)?;
        esam3::run_esam3_boxes(
            &sessions.decoder,
            &features,
            &sessions.prompt,
            esam3::ESAM3_FACE_SCORE_THRESHOLD,
        )
    }

    fn faces(&mut self, image: &DynamicImage) -> Result<Vec<FittedFace>> {
        let detections = match self.boxes(image) {
            Err(error) if self.context.status().active != Preference::Cpu => {
                self.sessions = None;
                self.context.fall_back(&error);
                self.boxes(image)?
            }
            result => result?,
        };
        face::fit_faces(image.as_rgb8().unwrap(), &detections, &self.landmarks, 0.0)
    }
}

#[derive(Clone, Copy, Serialize)]
struct Face {
    x: f32,
    y: f32,
    size: f32,
    openness: f32,
    closed: bool,
    focus: f64,
}

struct Layout {
    aspect: f32,
    faces: Vec<Face>,
    colors: RgbImage,
}

impl Layout {
    fn align(&self, other: &Self) -> Option<(f32, Vec<Face>)> {
        if (self.aspect / other.aspect - 1.0).abs() > 0.02 || self.faces.len() != other.faces.len()
        {
            return None;
        }
        let mut available = other.faces.clone();
        let mut matches = Vec::with_capacity(available.len());
        for face in &self.faces {
            let distance = |candidate: &Face| {
                ((candidate.x - face.x) * self.aspect).hypot(candidate.y - face.y)
            };
            let (index, hit) = available
                .iter()
                .enumerate()
                .min_by(|a, b| distance(a.1).total_cmp(&distance(b.1)))?;
            if distance(hit) > (face.size * 0.75).clamp(0.035, 0.10)
                || !(0.65..=1.55).contains(&(hit.size / face.size))
            {
                return None;
            }
            matches.push(available.swap_remove(index));
        }
        let mut differences: Vec<_> = self
            .colors
            .pixels()
            .zip(other.colors.pixels())
            .map(|(a, b)| (0..3).map(|i| f32::from(a[i].abs_diff(b[i]))).sum::<f32>() / 3.0)
            .collect();
        let average = differences.iter().sum::<f32>() / differences.len() as f32;
        differences.sort_unstable_by(|a, b| b.total_cmp(a));
        let changed = differences.len() / 10;
        let local = differences[..changed].iter().sum::<f32>() / changed as f32;
        (average < 22.0 && local < 58.0).then_some((average + local, matches))
    }
}

struct Series {
    renderer: ThumbnailRenderer,
    detector: Option<Detector>,
    groups: Vec<Layout>,
    jpeg: Vec<u8>,
}

impl Series {
    fn analyze(&mut self, path: &Path, raw: Option<&RawFrame>) -> Result<CString> {
        let image = DynamicImage::ImageRgb8(self.renderer.inference_base(path, raw)?);
        let (w, h) = (image.width() as f32, image.height() as f32);
        let small = image.thumbnail(ANALYSIS_DIM, ANALYSIS_DIM);
        let gray = small.to_luma8();
        let focus = normalized_focus(peak_focus(&gray));
        let exposure = exposure_metric(&gray);
        let mut faces = Vec::new();
        if let Some(model) = &mut self.detector {
            let detected = model.faces(&image)?;
            let full = image.to_luma8();
            for face in main_faces(&detected, w.min(h)) {
                let (min, max) = face.eye_bounds();
                let openness = face.eye_openness();
                faces.push(Face {
                    x: ((min[0] + max[0]) / (2.0 * w)).clamp(0.0, 1.0),
                    y: ((min[1] + max[1]) / (2.0 * h)).clamp(0.0, 1.0),
                    size: face.size() / h,
                    openness,
                    closed: openness < EYES_CLOSED_RATIO,
                    focus: normalized_focus(eye_focus(&full, face)),
                });
            }
            faces.sort_by(|a, b| a.x.total_cmp(&b.x));
        }
        let eye_focus = if faces.is_empty() {
            focus
        } else {
            faces.iter().map(|f| f.focus).sum::<f64>() / faces.len() as f64
        };
        let score = if faces.is_empty() {
            focus * 0.8 + exposure * 0.2
        } else {
            eye_focus * 0.7 + focus * 0.2 + exposure * 0.1
        };
        let colors = imageops::thumbnail(small.as_rgb8().unwrap(), 32, 24);
        let mut layout = Layout {
            aspect: w / h,
            faces,
            colors,
        };
        let matched = self
            .groups
            .iter()
            .enumerate()
            .filter_map(|(id, sample)| {
                sample
                    .align(&layout)
                    .map(|(distance, faces)| (id, distance, faces))
            })
            .min_by(|a, b| a.1.total_cmp(&b.1));
        let group = if let Some((id, _, aligned)) = matched {
            layout.faces = aligned;
            id
        } else {
            self.groups.len()
        };

        self.jpeg.clear();
        JpegEncoder::new_with_quality(&mut self.jpeg, 93).encode_image(&image)?;
        let result = CString::new(serde_json::to_vec(&json!({
            "group": group,
            "score": score,
            "faces": layout.faces,
            "jpegBytes": self.jpeg.len(),
            "provider": self.detector.as_ref().map(|model| model.context.status()),
        }))?)?;
        if group == self.groups.len() {
            self.groups.push(layout);
        }
        Ok(result)
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn series_open(
    directory: *const c_char,
    runtime: *const c_char,
    options: *const c_char,
) -> *mut Series {
    ffi_result(ptr::null_mut(), || {
        let detector = if directory.is_null() {
            None
        } else {
            Some(Detector::open(
                Path::new(unsafe { ffi_string(directory)? }),
                Path::new(unsafe { ffi_string(runtime)? }),
                serde_json::from_str(unsafe { ffi_string(options)? })?,
            )?)
        };
        Ok(Box::into_raw(Box::new(Series {
            renderer: ThumbnailRenderer::for_series(FACE_DIM)?,
            detector,
            groups: Vec::new(),
            jpeg: Vec::new(),
        })))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn series_analyze(
    series: *mut Series,
    path: *const c_char,
    raw: *const RawFrame,
    jpeg: *mut *const u8,
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        let series = unsafe { series.as_mut() }.context("Series review is closed.")?;
        let jpeg = unsafe { jpeg.as_mut() }.context("Missing series preview.")?;
        let output = unsafe { output.as_mut() }.context("Missing analysis output.")?;
        let path = Path::new(unsafe { ffi_string(path)? });
        let result = series.analyze(path, unsafe { raw.as_ref() })?;
        *jpeg = series.jpeg.as_ptr();
        *output = result.into_raw();
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn series_close(series: *mut Series) {
    if !series.is_null() {
        drop(unsafe { Box::from_raw(series) });
    }
}
