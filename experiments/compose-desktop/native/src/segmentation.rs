use std::{
    ffi::{CString, c_char, c_int, c_void},
    path::{Path, PathBuf},
    ptr,
    sync::Mutex,
    time::Instant,
};

use anyhow::{Context, Result, ensure};
use image::{DynamicImage, GenericImageView, GrayImage};
use ort::session::Session;
use serde_json::json;

use crate::{
    ai::models::ModelSession,
    masks::{AutomaticMethod, MaskBitmap},
    photo_models,
    raw::{RawFrame, ffi_result, ffi_string},
    semantic::{
        provider::{InferenceContext, Options, Preference},
    },
    thumbnail::ThumbnailRenderer,
};

#[allow(dead_code)]
#[path = "../../../../src-tauri/src/ai/esam3.rs"]
pub(crate) mod esam3;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/ai/guided_filter.rs"]
pub(crate) mod guided_filter;
#[path = "../../../../src-tauri/src/ai/segmentation.rs"]
mod inference;

use guided_filter::fast_color_guided_filter;

const MANIFEST: &str = include_str!("segmentation-models.json");
const SAM_ENCODER: &str = "sam_vit_b_01ec64_encoder.onnx";
const SAM_DECODER: &str = "sam_vit_b_01ec64_decoder.onnx";
const BIREFNET: &str = "birefnet_general_lite.onnx";
const ESAM_ENCODER: &str = "efficientsam3_ev_m_image_encoder.onnx";
const ESAM_DECODER: &str = "efficientsam3_ev_m_decoder.onnx";
const SKY_PROMPT: &str = "efficientsam3_sky_prompt.bin";

pub(crate) struct EsamSessions {
    pub encoder: Mutex<ModelSession>,
    pub decoder: Mutex<ModelSession>,
    pub prompt: esam3::Esam3Prompt,
}

impl EsamSessions {
    pub(crate) fn open(
        context: &InferenceContext,
        directory: &Path,
        name: &str,
        prompt: &str,
    ) -> Result<Self> {
        let session = |file: &str, kind: &str| {
            context
                .session(&directory.join(file), &format!("{name}-{kind}"), None)
                .map(|session| Mutex::new(ModelSession(session)))
        };
        Ok(Self {
            encoder: session(ESAM_ENCODER, "encoder")?,
            decoder: session(ESAM_DECODER, "decoder")?,
            prompt: esam3::Esam3Prompt::from_bytes(&std::fs::read(directory.join(prompt))?)?,
        })
    }
}

fn birefnet_cpu_splits() -> String {
    // Each of these split nodes in the pinned model has 16 or 32 outputs plus its input.
    // WebGPU on supported Windows drivers can expose only 16 storage bindings to the shader.
    std::iter::once("/decoder/Split".to_owned())
        .chain((1..=49).map(|index| format!("/decoder/Split_{index}")))
        .collect::<Vec<_>>()
        .join("\n")
}

fn verify(directory: &Path) -> Result<()> {
    photo_models::verify(directory, MANIFEST).context("Invalid automatic mask models")
}

struct Source {
    path: PathBuf,
    key: String,
    image: DynamicImage,
    embeddings: Option<inference::ImageEmbeddings>,
}

struct Segmenter {
    model_dir: PathBuf,
    sky_only: bool,
    sam_context: InferenceContext,
    foreground_context: InferenceContext,
    renderer: Option<ThumbnailRenderer>,
    source: Option<Source>,
    sam: Option<(Mutex<Session>, Mutex<Session>)>,
    foreground: Option<Mutex<Session>>,
    sky: Option<EsamSessions>,
}

impl Segmenter {
    fn context(&self, method: AutomaticMethod) -> &InferenceContext {
        match method {
            AutomaticMethod::Subject => &self.sam_context,
            AutomaticMethod::Foreground | AutomaticMethod::Sky => &self.foreground_context,
        }
    }

    fn prepare(&mut self, path: &Path, key: &str, frame: Option<&RawFrame>) -> Result<()> {
        if self
            .source
            .as_ref()
            .is_some_and(|source| source.path == path && source.key == key)
        {
            return Ok(());
        }
        if self.renderer.is_none() {
            self.renderer = Some(ThumbnailRenderer::new(None)?);
        }
        let rgb = self
            .renderer
            .as_mut()
            .unwrap()
            .inference_base(path, frame)?;
        self.source = Some(Source {
            path: path.to_owned(),
            key: key.to_owned(),
            image: DynamicImage::ImageRgb8(rgb),
            embeddings: None,
        });
        Ok(())
    }

    fn prepare_subject(&mut self) -> Result<()> {
        let source = self
            .source
            .as_mut()
            .context("Missing photo for automatic masking.")?;
        if self.sam.is_none() {
            let encoder =
                self.sam_context
                    .session(&self.model_dir.join(SAM_ENCODER), "sam-encoder", None)?;
            let decoder =
                self.sam_context
                    .session(&self.model_dir.join(SAM_DECODER), "sam-decoder", None)?;
            self.sam = Some((Mutex::new(encoder), Mutex::new(decoder)));
        }
        if !source
            .embeddings
            .as_ref()
            .is_some_and(|embeddings| embeddings.path_hash == source.key)
        {
            let (encoder, _) = self.sam.as_ref().unwrap();
            let mut embeddings = inference::generate_image_embeddings(&source.image, encoder)?;
            embeddings.path_hash.clone_from(&source.key);
            source.embeddings = Some(embeddings);
        }
        Ok(())
    }

    fn mask(&mut self, method: AutomaticMethod, [x1, y1, x2, y2]: [f32; 4]) -> Result<Option<GrayImage>> {
        match method {
            AutomaticMethod::Subject => {
                self.prepare_subject()?;
                let source = self.source.as_ref().unwrap();
                let (_, decoder) = self.sam.as_ref().unwrap();
                let embeddings = source.embeddings.as_ref().unwrap();
                let (width, height) = source.image.dimensions();
                let point = |x: f32, y: f32| {
                    (
                        f64::from(x) * f64::from(width - 1),
                        f64::from(y) * f64::from(height - 1),
                    )
                };
                inference::run_sam_decoder(
                    decoder,
                    embeddings,
                    point(x1, y1),
                    point(x2, y2),
                    Some(&source.image),
                ).map(Some)
            }
            AutomaticMethod::Foreground => {
                let source = self
                    .source
                    .as_ref()
                    .context("Missing photo for automatic masking.")?;
                if self.foreground.is_none() {
                    self.foreground = Some(Mutex::new(self.foreground_context.session(
                        &self.model_dir.join(BIREFNET),
                        "birefnet",
                        Some(&birefnet_cpu_splits()),
                    )?));
                }
                inference::run_birefnet_model(
                    &source.image,
                    self.foreground.as_ref().unwrap(),
                    |run| Ok(run?),
                )
                .map(Some)
            }
            AutomaticMethod::Sky => {
                let source = self
                    .source
                    .as_ref()
                    .context("Missing photo for automatic masking.")?;
                if self.sky.is_none() {
                    self.sky = Some(EsamSessions::open(
                        &self.foreground_context,
                        &self.model_dir,
                        "sky",
                        SKY_PROMPT,
                    )?);
                }
                let sky = self.sky.as_ref().unwrap();
                let features = esam3::run_esam3_image_encoder(&source.image, &sky.encoder)?;
                esam3::run_esam3_decoder(
                    &sky.decoder,
                    &features,
                    &sky.prompt,
                    &source.image,
                    esam3::ESAM3_SKY_SCORE_THRESHOLD,
                    esam3::ESAM3_SKY_REFINE_EPS,
                )
            }
        }
    }

    fn run<T>(
        &mut self,
        method: AutomaticMethod,
        work: impl Fn(&mut Self) -> Result<T>,
    ) -> Result<T> {
        match work(self) {
            Err(failure) if self.context(method).status().active != Preference::Cpu => {
                match method {
                    AutomaticMethod::Subject => {
                        self.sam_context.fall_back(&failure);
                        self.sam = None;
                        if let Some(source) = &mut self.source {
                            source.embeddings = None;
                        }
                    }
                    AutomaticMethod::Foreground => {
                        self.foreground_context.fall_back(&failure);
                        self.foreground = None;
                    }
                    AutomaticMethod::Sky => {
                        self.foreground_context.fall_back(&failure);
                        self.sky = None;
                    }
                }
                work(self).context("Automatic masking also failed on the CPU.")
            }
            result => result,
        }
    }
}

#[unsafe(no_mangle)]
extern "C" fn segmentation_manifest() -> *const c_char {
    concat!(include_str!("segmentation-models.json"), "\0")
        .as_ptr()
        .cast()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn segmentation_verify(directory: *const c_char) -> c_int {
    ffi_result(1, || {
        verify(Path::new(unsafe { ffi_string(directory)? }))?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn segmentation_open(
    directory: *const c_char,
    runtime: *const c_char,
    options: *const c_char,
) -> *mut Segmenter {
    unsafe { open_segmenter(directory, runtime, options, false) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn segmentation_open_sky(
    directory: *const c_char, runtime: *const c_char, options: *const c_char,
) -> *mut Segmenter {
    unsafe { open_segmenter(directory, runtime, options, true) }
}

unsafe fn open_segmenter(
    directory: *const c_char, runtime: *const c_char, options: *const c_char, sky_only: bool,
) -> *mut Segmenter {
    ffi_result(ptr::null_mut(), || {
        let model_dir = PathBuf::from(unsafe { ffi_string(directory)? }).canonicalize()?;
        photo_models::verify(&model_dir, if sky_only { photo_models::SKY } else { MANIFEST })?;
        let runtime = Path::new(unsafe { ffi_string(runtime)? });
        let options: Options = serde_json::from_str(unsafe { ffi_string(options)? })?;
        let context = InferenceContext::open(runtime, options)?;
        Ok(Box::into_raw(Box::new(Segmenter {
            model_dir,
            sky_only,
            sam_context: context.clone(),
            foreground_context: context,
            renderer: None,
            source: None,
            sam: None,
            foreground: None,
            sky: None,
        })))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn segmentation_release_sessions(segmenter: *mut Segmenter) {
    if let Some(segmenter) = unsafe { segmenter.as_mut() } {
        segmenter.sam = None;
        segmenter.foreground = None;
        segmenter.sky = None;
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn segmentation_close(segmenter: *mut Segmenter) {
    if !segmenter.is_null() {
        drop(unsafe { Box::from_raw(segmenter) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn segmentation_prepare_subject(
    segmenter: *mut Segmenter,
    path: *const c_char,
    key: *const c_char,
    raw: *const c_void,
) -> c_int {
    ffi_result(1, || {
        let segmenter =
            unsafe { segmenter.as_mut() }.context("Automatic masking is unavailable.")?;
        ensure!(!segmenter.sky_only, "Subject models are unavailable.");
        let path = Path::new(unsafe { ffi_string(path)? });
        let key = unsafe { ffi_string(key)? };
        segmenter.prepare(path, key, unsafe { raw.cast::<RawFrame>().as_ref() })?;
        segmenter.run(AutomaticMethod::Subject, Segmenter::prepare_subject)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn segmentation_run(
    segmenter: *mut Segmenter,
    path: *const c_char,
    key: *const c_char,
    raw: *const c_void,
    method: c_int,
    points: *const [f32; 4],
    output: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        let start = Instant::now();
        let segmenter =
            unsafe { segmenter.as_mut() }.context("Automatic masking is unavailable.")?;
        let output = unsafe { output.as_mut() }.context("Missing automatic mask output.")?;
        let path = Path::new(unsafe { ffi_string(path)? });
        let key = unsafe { ffi_string(key)? };
        let method = match method {
            0 => AutomaticMethod::Subject,
            1 => AutomaticMethod::Foreground,
            2 => AutomaticMethod::Sky,
            _ => anyhow::bail!("Invalid automatic mask method."),
        };
        ensure!(segmenter.sky_only == matches!(method, AutomaticMethod::Sky), "The selected mask model is unavailable.");
        let points = unsafe { points.as_ref() }.copied().unwrap_or_default();
        ensure!(
            points.iter().all(|point| (0.0..=1.0).contains(point)),
            "Invalid automatic mask coordinates."
        );
        segmenter.prepare(path, key, unsafe { raw.cast::<RawFrame>().as_ref() })?;
        let mask = segmenter.run(method, |segmenter| segmenter.mask(method, points))?
            .context("No sky found.")?;
        ensure!(
            mask.as_raw().iter().any(|&alpha| alpha >= 128),
            if matches!(method, AutomaticMethod::Sky) {
                "No sky found."
            } else {
                "No clear subject found. Try drawing a frame around it."
            }
        );
        let bitmap = MaskBitmap::encode(&mask)?;
        let status = segmenter.context(method).status();
        if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
            eprintln!(
                "Automatic mask {method:?}: {:?}, {} ms, {:?}",
                status.active,
                start.elapsed().as_millis(),
                status.fallback
            );
        }
        *output = CString::new(serde_json::to_vec(
            &json!({ "bitmap": bitmap, "provider": status }),
        )?)?
        .into_raw();
        Ok(0)
    })
}
