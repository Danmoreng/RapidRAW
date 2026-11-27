use std::{
    ffi::{c_char, c_int},
    path::{Path, PathBuf},
    ptr,
    sync::Mutex,
};

use anyhow::{Context, Result, anyhow, ensure};
use ort::{
    environment::Environment,
    session::{OutputSelector, RunOptions, Session},
    value::{Outlet, TensorElementType, TensorRef, ValueType},
};
use tokenizers::Tokenizer;

use crate::{
    export::load_raster_source,
    export_metadata::is_cr3,
    raw::{ffi_result, ffi_string},
    render::color_space::srgb_encode,
    thumbnail::ThumbnailRenderer,
};

mod assets;
mod image;
#[cfg(test)]
mod tests;

pub(crate) const DIMENSIONS: usize = 768;
pub(crate) const PROFILE: &str = "embeddinggemma2-fp32-daa72c5124-rapidraw-base-v1";
pub(crate) const MODEL_MANIFEST: &str = assets::MANIFEST;
const MODALITY_WIDTH: usize = 512;
const QUERY_PREFIX: &str = "task: search result | query: ";
const MAX_QUERY_BYTES: usize = 8192;
const MAX_QUERY_TOKENS: usize = 512;
const TEXT_OUTPUT: &str = "sentence_embedding";
const IMAGE_FEATURES: &str = "image_features";
const RESERVED_MODALITIES: [u32; 3] = [258880, 258881, 258884];
static LOADED_RUNTIME: Mutex<Option<PathBuf>> = Mutex::new(None);

pub(crate) type Embedding = [f32; DIMENSIONS];

pub(crate) struct SemanticModel {
    tokenizer: Tokenizer,
    text: Session,
    vision: Session,
    raw: Option<ThumbnailRenderer>,
}

impl SemanticModel {
    pub(crate) fn open(directory: &Path, runtime: &Path) -> Result<Self> {
        let assets = assets::verify(directory)?;
        let environment = runtime_environment(runtime)?;
        let tokenizer = Tokenizer::from_file(assets.tokenizer)
            .map_err(|error| anyhow!("Could not read the model tokenizer: {error}"))?;
        let text = cpu_session(&environment, &assets.text)
            .context("Could not open the text ONNX graph.")?;
        let vision = cpu_session(&environment, &assets.vision)
            .context("Could not open the vision ONNX graph.")?;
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
            tokenizer,
            text,
            vision,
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
        self.backbone(ids, &[])
    }

    pub(crate) fn embed_image(&mut self, path: &Path) -> Result<Embedding> {
        let rgb = if is_cr3(path) {
            if self.raw.is_none() {
                self.raw = Some(
                    ThumbnailRenderer::new(None)
                        .context("Could not initialize the RAW embedding preview.")?,
                );
            }
            self.raw
                .as_mut()
                .expect("initialized RAW preview")
                .semantic_base(path)?
        } else {
            let source = load_raster_source(path)?;
            let pixels = source
                .rgba
                .into_iter()
                .flat_map(|[r, g, b, a]| {
                    [r, g, b].map(|sample| {
                        (srgb_encode(sample * a.clamp(0.0, 1.0)).clamp(0.0, 1.0) * 255.0).round()
                            as u8
                    })
                })
                .collect();
            ::image::RgbImage::from_raw(source.width, source.height, pixels)
                .context("Invalid sRGB photo.")?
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
        let outputs = self.vision.run(ort::inputs![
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
        self.backbone(ids, &features)
    }

    fn backbone(&mut self, tokens: Vec<i64>, features: &[f32]) -> Result<Embedding> {
        let mask = vec![1_i64; tokens.len()];
        let size = [1, tokens.len()];
        let empty = TensorRef::<f32>::from_array_view(([0, MODALITY_WIDTH], &[][..]))?;
        let options =
            RunOptions::new()?.with_outputs(OutputSelector::no_default().with(TEXT_OUTPUT));
        let outputs = self.text.run_with_options(ort::inputs![
            "input_ids" => TensorRef::from_array_view((size, tokens.as_slice()))?,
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

fn runtime_environment(runtime: &Path) -> Result<Environment> {
    let runtime = runtime
        .canonicalize()
        .context("The ONNX Runtime library is missing.")?;
    ensure!(
        runtime.is_file(),
        "The ONNX Runtime location is not a library file."
    );
    let mut loaded = LOADED_RUNTIME
        .lock()
        .map_err(|_| anyhow!("The ONNX Runtime state is unavailable."))?;
    if let Some(path) = loaded.as_ref() {
        ensure!(
            path == &runtime,
            "Restart RapidRAW to select a different ONNX Runtime library."
        );
    }
    let builder = ort::init_from(&runtime).context("Could not load the ONNX Runtime library.")?;
    *loaded = Some(runtime);
    Ok(builder
        .with_name("RapidRAW semantic search")
        .with_telemetry(false)
        .build()?)
}

fn cpu_session(environment: &Environment, path: &Path) -> Result<Session> {
    let builder = Session::builder(environment)?
        .with_intra_threads(4)
        .map_err(|error| anyhow!("{error}"))?
        .with_inter_threads(1)
        .map_err(|error| anyhow!("{error}"))?
        .with_parallel_execution(false)
        .map_err(|error| anyhow!("{error}"))?;
    let mut builder = builder
        .with_execution_providers([ort::ep::CPU::default()
            .with_arena_allocator(true)
            .build()
            .error_on_failure()])
        .map_err(|error| anyhow!("{error}"))?;
    Ok(builder.commit_from_file(path)?)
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
    concat!(include_str!("embeddinggemma2-fp32.json"), "\0")
        .as_ptr()
        .cast()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn semantic_verify_assets(directory: *const c_char) -> c_int {
    ffi_result(1, || {
        let directory = Path::new(unsafe { ffi_string(directory)? });
        assets::verify(directory)?;
        Ok(0)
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
