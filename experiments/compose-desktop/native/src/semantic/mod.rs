use std::{
    ffi::{CString, c_char, c_int},
    path::Path,
    ptr,
    sync::Mutex,
};

use ::image::DynamicImage;
use anyhow::{Context, Result, anyhow, ensure};
use ort::{
    session::{OutputSelector, RunOptions},
    value::{Outlet, TensorElementType, TensorRef, ValueType},
};
use tokenizers::Tokenizer;

use crate::{
    export::{decode_raster, linear_raster_source},
    export_metadata::is_cr3,
    raw::{ffi_result, ffi_string},
    render::color_space::srgb_encode,
    thumbnail::ThumbnailRenderer,
};

pub(crate) mod assets;
pub(crate) use assets::Precision;
mod image;
pub(crate) mod provider;
#[cfg(test)]
mod tests;

pub(crate) const DIMENSIONS: usize = 768;
// Keep the existing on-disk identity for this embedding space. The pinned FP16 export
// uses the same checkpoint, tokenizer, 280-token image contract and normalized vectors.
pub(crate) const PROFILE: &str = "embeddinggemma2-fp32-daa72c5124-rapidraw-base-v2";
pub(crate) const MODEL_MANIFEST: &str = include_str!("embeddinggemma2-fp32.json");
const MODALITY_WIDTH: usize = 512;
const QUERY_PREFIX: &str = "task: search result | query: ";
const MAX_QUERY_BYTES: usize = 8192;
const MAX_QUERY_TOKENS: usize = 512;
const TEXT_OUTPUT: &str = "sentence_embedding";
const IMAGE_FEATURES: &str = "image_features";
const RESERVED_MODALITIES: [u32; 3] = [258880, 258881, 258884];

pub(crate) type Embedding = [f32; DIMENSIONS];

pub(crate) struct SemanticModel {
    precision: Precision,
    tokenizer: Tokenizer,
    assets: assets::ModelAssets,
    provider: provider::Provider,
    sessions: Option<provider::Sessions>,
    raw: Option<ThumbnailRenderer>,
}

impl SemanticModel {
    pub(crate) fn open(directory: &Path, runtime: &Path) -> Result<Self> {
        Self::open_profile(
            directory,
            runtime,
            &provider::Options::cpu(),
            Precision::Fp32,
        )
    }

    fn open_with_provider(
        directory: Option<&Path>,
        fp16_directory: Option<&Path>,
        runtime: &Path,
        options: &provider::Options,
    ) -> Result<Self> {
        if let Some(gpu_model) = fp16_directory {
            if provider::Provider::prefers_fp16(runtime, options) {
                match Self::open_profile(gpu_model, runtime, options, Precision::Fp16) {
                    Ok(model)
                        if model.provider.status.active != provider::Preference::Cpu
                            || directory.is_none() =>
                    {
                        return Ok(model);
                    }
                    Err(error) if directory.is_none() => return Err(error),
                    _ => {}
                }
            }
        }
        if let Some(directory) = directory {
            return Self::open_profile(directory, runtime, options, Precision::Fp32);
        }
        let directory = fp16_directory.context("Choose or download the EmbeddingGemma 2 model.")?;
        Self::open_profile(directory, runtime, options, Precision::Fp16)
    }

    fn open_profile(
        directory: &Path,
        runtime: &Path,
        options: &provider::Options,
        precision: Precision,
    ) -> Result<Self> {
        let assets = assets::verify(directory, precision)?;
        let tokenizer = Tokenizer::from_file(&assets.tokenizer)
            .map_err(|error| anyhow!("Could not read the model tokenizer: {error}"))?;
        let (provider, sessions) = provider::Provider::activate(runtime, options, &assets)?;
        let (text, vision) = (&sessions.text, &sessions.vision);
        ensure!(
            text.inputs().len() == 5 && vision.inputs().len() == 2,
            "Unexpected ONNX input count."
        );
        use TensorElementType::{Float32, Int64};
        tensor_contract(text.inputs(), "input_ids", Int64, &[-1, -1])?;
        tensor_contract(text.inputs(), "attention_mask", Int64, &[-1, -1])?;
        for name in [IMAGE_FEATURES, "video_features", "audio_features"] {
            tensor_contract(text.inputs(), name, Float32, &[-1, MODALITY_WIDTH as i64])?;
        }
        tensor_contract(
            text.outputs(),
            TEXT_OUTPUT,
            Float32,
            &[-1, DIMENSIONS as i64],
        )?;
        tensor_contract(
            vision.inputs(),
            "pixel_values",
            Float32,
            &[-1, -1, image::RGB_PER_PATCH as i64],
        )?;
        tensor_contract(vision.inputs(), "pixel_position_ids", Int64, &[-1, -1, 2])?;
        tensor_contract(
            vision.outputs(),
            IMAGE_FEATURES,
            Float32,
            &[-1, MODALITY_WIDTH as i64],
        )?;
        Ok(Self {
            precision,
            tokenizer,
            assets,
            provider,
            sessions: Some(sessions),
            raw: None,
        })
    }

    pub(crate) fn embed_text(&mut self, query: &str) -> Result<Embedding> {
        let query = query.trim();
        ensure!(!query.is_empty(), "Enter a photo search query.");
        ensure!(
            query.len() <= MAX_QUERY_BYTES,
            "The photo search query is too long."
        );
        let ids = self.tokens(&format!("{QUERY_PREFIX}{query}"))?;
        ensure!(
            ids.len() <= MAX_QUERY_TOKENS,
            "The photo search query has too many tokens."
        );
        ensure!(
            ids.iter()
                .all(|&id| !RESERVED_MODALITIES.contains(&(id as u32))),
            "The photo search query contains a reserved model token."
        );
        self.run_with_fallback(|model| model.backbone(&ids, &[]))
    }

    pub(crate) fn embed_image(&mut self, path: &Path) -> Result<Embedding> {
        let rgb = if is_cr3(path) {
            if self.raw.is_none() {
                self.raw = Some(
                    ThumbnailRenderer::for_semantic_index()
                        .context("Could not initialize the RAW embedding preview.")?,
                );
            }
            self.raw
                .as_mut()
                .expect("initialized RAW preview")
                .semantic_base(path)?
        } else {
            raster_thumbnail(path)?
        };
        self.embed_tensors(&image::prepare(&rgb)?)
    }

    fn tokens(&self, text: &str) -> Result<Vec<i64>> {
        let encoding = self
            .tokenizer
            .encode(text, true)
            .map_err(|error| anyhow!("The model tokenizer failed: {error}"))?;
        Ok(encoding.get_ids().iter().map(|&id| i64::from(id)).collect())
    }

    fn embed_tensors(&mut self, input: &image::ImageTensors) -> Result<Embedding> {
        self.run_with_fallback(|model| model.infer_image(input))
    }

    fn run_with_fallback(
        &mut self,
        operation: impl Fn(&mut Self) -> Result<Embedding>,
    ) -> Result<Embedding> {
        if self.sessions.is_none() {
            self.sessions = Some(self.provider.cpu(&self.assets)?);
        }
        loop {
            match operation(self) {
                Err(error) if self.provider.status.active != provider::Preference::Cpu => {
                    self.sessions = None;
                    self.sessions = Some(
                        self.provider
                            .fallback(&self.assets, format!("GPU inference failed: {error:#}"))?,
                    );
                }
                result => return result,
            }
        }
    }

    fn infer_image(&mut self, input: &image::ImageTensors) -> Result<Embedding> {
        let sessions = self
            .sessions
            .as_mut()
            .context("The inference sessions are unavailable.")?;
        let outputs = sessions.vision.run(ort::inputs![
            "pixel_values" => TensorRef::from_array_view(([1, image::PATCHES, image::RGB_PER_PATCH], input.pixels.as_slice()))?,
            "pixel_position_ids" => TensorRef::from_array_view(([1, image::PATCHES, 2], input.positions.as_slice()))?,
        ]).context("The vision graph could not embed the photo.")?;
        let (shape, features) = outputs
            .get(IMAGE_FEATURES)
            .context("No image features returned.")?
            .try_extract_tensor::<f32>()?;
        ensure!(
            &shape[..] == [input.tokens as i64, MODALITY_WIDTH as i64]
                && features.iter().all(|value| value.is_finite()),
            "Unexpected vision token count or invalid image features."
        );
        let features = features.to_vec();
        drop(outputs);
        let marker = "<|image>".to_owned() + &"<|image|>".repeat(input.tokens) + "<image|>";
        let ids = self.tokens(&marker)?;
        ensure!(
            ids.starts_with(&[2, 255999])
                && ids.ends_with(&[258882, 1])
                && ids.len() == input.tokens + 4
                && ids[2..ids.len() - 2]
                    .iter()
                    .all(|&id| id == i64::from(RESERVED_MODALITIES[0])),
            "The image placeholders do not match the vision tokens."
        );
        self.backbone(&ids, &features)
    }

    fn backbone(&mut self, tokens: &[i64], features: &[f32]) -> Result<Embedding> {
        let mask = vec![1_i64; tokens.len()];
        let size = [1, tokens.len()];
        let empty = TensorRef::<f32>::from_array_view(([0, MODALITY_WIDTH], &[][..]))?;
        let options =
            RunOptions::new()?.with_outputs(OutputSelector::no_default().with(TEXT_OUTPUT));
        let sessions = self
            .sessions
            .as_mut()
            .context("The inference sessions are unavailable.")?;
        let outputs = sessions.text.run_with_options(ort::inputs![
            "input_ids" => TensorRef::from_array_view((size, tokens))?,
            "attention_mask" => TensorRef::from_array_view((size, mask.as_slice()))?,
            IMAGE_FEATURES => TensorRef::from_array_view(([features.len() / MODALITY_WIDTH, MODALITY_WIDTH], features))?,
            "video_features" => &*empty,
            "audio_features" => &*empty,
        ], &options).context("The text graph failed to generate an embedding.")?;
        let (shape, values) = outputs
            .get(TEXT_OUTPUT)
            .context("No sentence embedding returned.")?
            .try_extract_tensor::<f32>()?;
        ensure!(
            &shape[..] == [1, DIMENSIONS as i64],
            "Unexpected embedding dimensions."
        );
        validate_embedding(values)?;
        Ok(values.try_into()?)
    }
}

pub(crate) fn raster_thumbnail(path: &Path) -> Result<::image::RgbImage> {
    let source = match decode_raster(path)? {
        // The original sRGB bytes are already the exact model input before resizing.
        // Avoid the linear float round trip for opaque, unprofiled RGB8 files.
        (DynamicImage::ImageRgb8(rgb), None) => return Ok(rgb),
        (image, profile) => linear_raster_source(image, profile)?,
    };
    let pixels = source
        .rgba
        .into_iter()
        .flat_map(|[r, g, b, a]| {
            [r, g, b].map(|sample| {
                (srgb_encode(sample * a.clamp(0.0, 1.0)).clamp(0.0, 1.0) * 255.0).round() as u8
            })
        })
        .collect();
    ::image::RgbImage::from_raw(source.width, source.height, pixels).context("Invalid sRGB photo.")
}

pub(crate) fn validate_embedding(values: &[f32]) -> Result<()> {
    ensure!(
        values.len() == DIMENSIONS && values.iter().all(|value| value.is_finite()),
        "Invalid embedding values."
    );
    let sum: f64 = values.iter().map(|&value| f64::from(value).powi(2)).sum();
    ensure!(
        (sum.sqrt() - 1.0).abs() <= 1e-4,
        "The embedding is not L2-normalized."
    );
    Ok(())
}

fn tensor_contract(
    outlets: &[Outlet],
    name: &str,
    kind: TensorElementType,
    dimensions: &[i64],
) -> Result<()> {
    let outlet = outlets
        .iter()
        .find(|value| value.name() == name)
        .with_context(|| format!("Missing model tensor {name}."))?;
    ensure!(
        matches!(outlet.dtype(), ValueType::Tensor { ty, shape, .. } if *ty == kind && &shape[..] == dimensions),
        "Unexpected model tensor contract for {name}."
    );
    Ok(())
}

#[unsafe(no_mangle)]
extern "C" fn semantic_model_manifest() -> *const c_char {
    Precision::Fp32.manifest().as_ptr()
}

#[unsafe(no_mangle)]
extern "C" fn semantic_model_fp16_manifest() -> *const c_char {
    Precision::Fp16.manifest().as_ptr()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_verify_assets(directory: *const c_char) -> c_int {
    ffi_result(1, || {
        let directory = Path::new(unsafe { ffi_string(directory)? });
        assets::verify(directory, Precision::Fp32)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_verify_fp16_assets(directory: *const c_char) -> c_int {
    ffi_result(1, || {
        let directory = Path::new(unsafe { ffi_string(directory)? });
        assets::verify(directory, Precision::Fp16)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_prefers_fp16(
    runtime: *const c_char,
    options: *const c_char,
) -> c_int {
    ffi_result(0, || {
        let runtime = Path::new(unsafe { ffi_string(runtime)? });
        let options = serde_json::from_str(unsafe { ffi_string(options)? })?;
        Ok(i32::from(provider::Provider::prefers_fp16(
            runtime, &options,
        )))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_model_open(
    directory: *const c_char,
    runtime: *const c_char,
) -> *mut Mutex<SemanticModel> {
    ffi_result(ptr::null_mut(), || {
        let directory = Path::new(unsafe { ffi_string(directory)? });
        let runtime = Path::new(unsafe { ffi_string(runtime)? });
        Ok(Box::into_raw(Box::new(Mutex::new(SemanticModel::open(
            directory, runtime,
        )?))))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_model_open_v2(
    directory: *const c_char,
    runtime: *const c_char,
    options: *const c_char,
) -> *mut Mutex<SemanticModel> {
    ffi_result(ptr::null_mut(), || {
        let directory = Path::new(unsafe { ffi_string(directory)? });
        let runtime = Path::new(unsafe { ffi_string(runtime)? });
        let options = serde_json::from_str(unsafe { ffi_string(options)? })?;
        Ok(Box::into_raw(Box::new(Mutex::new(
            SemanticModel::open_with_provider(Some(directory), None, runtime, &options)?,
        ))))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_model_open_v3(
    directory: *const c_char,
    fp16_directory: *const c_char,
    runtime: *const c_char,
    options: *const c_char,
) -> *mut Mutex<SemanticModel> {
    ffi_result(ptr::null_mut(), || {
        let path = |value: *const c_char| -> Result<Option<&Path>> {
            if value.is_null() {
                return Ok(None);
            }
            Ok(Some(Path::new(unsafe { ffi_string(value)? })))
        };
        let runtime = Path::new(unsafe { ffi_string(runtime)? });
        let options = serde_json::from_str(unsafe { ffi_string(options)? })?;
        let model = SemanticModel::open_with_provider(
            path(directory)?,
            path(fp16_directory)?,
            runtime,
            &options,
        )?;
        Ok(Box::into_raw(Box::new(Mutex::new(model))))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_model_status(
    handle: *const Mutex<SemanticModel>,
    result: *mut *mut c_char,
) -> c_int {
    ffi_result(1, || {
        let handle = unsafe { handle.as_ref() }.context("The embedding model is unavailable.")?;
        let result = unsafe { result.as_mut() }.context("Missing provider status output.")?;
        let model = handle
            .lock()
            .map_err(|_| anyhow!("The embedding model is unavailable."))?;
        #[derive(serde::Serialize)]
        struct ModelStatus<'a> {
            #[serde(flatten)]
            provider: &'a provider::Status,
            precision: Precision,
        }
        *result = CString::new(serde_json::to_vec(&ModelStatus {
            provider: &model.provider.status,
            precision: model.precision,
        })?)?
        .into_raw();
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_model_close(handle: *mut Mutex<SemanticModel>) {
    if !handle.is_null() {
        drop(unsafe { Box::from_raw(handle) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_embed_text(
    handle: *const Mutex<SemanticModel>,
    query: *const c_char,
    result: *mut Embedding,
) -> c_int {
    ffi_result(1, || {
        let handle = unsafe { handle.as_ref() }.context("The embedding model is unavailable.")?;
        let result = unsafe { result.as_mut() }.context("Missing embedding output.")?;
        let mut model = handle
            .lock()
            .map_err(|_| anyhow!("The embedding model is unavailable."))?;
        *result = model.embed_text(unsafe { ffi_string(query)? })?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_embed_image(
    handle: *const Mutex<SemanticModel>,
    filename: *const c_char,
    result: *mut Embedding,
) -> c_int {
    ffi_result(1, || {
        let handle = unsafe { handle.as_ref() }.context("The embedding model is unavailable.")?;
        let result = unsafe { result.as_mut() }.context("Missing embedding output.")?;
        let mut model = handle
            .lock()
            .map_err(|_| anyhow!("The embedding model is unavailable."))?;
        *result = model.embed_image(Path::new(unsafe { ffi_string(filename)? }))?;
        Ok(0)
    })
}
