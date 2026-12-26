use std::sync::Mutex;

use anyhow::{Result, ensure};
use image::imageops::{self, FilterType};
use image::{DynamicImage, GenericImageView, GrayImage};
use ndarray::{Array, Array4, ArrayViewD, IxDyn, s};
use ort::value::{Tensor, TensorRef};

use super::fast_color_guided_filter;
use crate::ai::models::ModelSession;

const ESAM3_INPUT_SIZE: u32 = 1008;
const ESAM3_INPUT_PADDING: u32 = 30;
const ESAM3_EXEMPLAR_SLOTS: usize = 8;
pub const ESAM3_SKY_SCORE_THRESHOLD: f32 = 0.6;
pub const ESAM3_TEXT_SCORE_THRESHOLD: f32 = 0.3;
pub const ESAM3_FACE_SCORE_THRESHOLD: f32 = 0.3;
const ESAM3_MASK_LOW: f32 = 0.3;
const ESAM3_MASK_HIGH: f32 = 0.7;
const ESAM3_REFINE_SIZE: u32 = 1024;
const ESAM3_REFINE_RADIUS: usize = 16;
pub const ESAM3_SKY_REFINE_EPS: f32 = 0.001;
pub const ESAM3_TEXT_REFINE_EPS: f32 = 0.01;

pub struct Esam3Features {
    pub path_hash: String,
    pub fpn: [Array<f32, IxDyn>; 3],
    pub pos: Array<f32, IxDyn>,
}

pub(crate) const ESAM3_PROMPT_TOKENS: usize = 16;
const ESAM3_EMBED_DIM: usize = 256;

pub struct Esam3Prompt {
    pub features: Array<f32, IxDyn>,
    pub padding: Array<f32, IxDyn>,
}

impl Esam3Prompt {
    pub fn from_bytes(bytes: &[u8]) -> Result<Self> {
        let feature_len = ESAM3_PROMPT_TOKENS * ESAM3_EMBED_DIM;
        ensure!(
            bytes.len() == (feature_len + ESAM3_PROMPT_TOKENS) * 4,
            "Invalid EfficientSAM3 prompt embedding."
        );
        let values: Vec<f32> = bytes
            .as_chunks::<4>()
            .0
            .iter()
            .map(|&chunk| f32::from_le_bytes(chunk))
            .collect();
        Ok(Self {
            features: Array::from_shape_vec(
                IxDyn(&[ESAM3_PROMPT_TOKENS, 1, ESAM3_EMBED_DIM]),
                values[..feature_len].to_vec(),
            )?,
            padding: Array::from_shape_vec(
                IxDyn(&[1, ESAM3_PROMPT_TOKENS]),
                values[feature_len..].to_vec(),
            )?,
        })
    }
}

pub(super) fn sigmoid(value: f32) -> f32 {
    1.0 / (1.0 + (-value).exp())
}

pub fn run_esam3_image_encoder(
    image: &DynamicImage,
    encoder_session: &Mutex<ModelSession>,
) -> Result<Esam3Features> {
    let size = ESAM3_INPUT_SIZE as usize;
    let padding = ESAM3_INPUT_PADDING as i64;
    let inner = ESAM3_INPUT_SIZE - 2 * ESAM3_INPUT_PADDING;
    let resized_rgb = image
        .resize_exact(inner, inner, FilterType::Triangle)
        .into_rgb8();

    let reflect = |i: usize| -> u32 {
        let (i, n) = (i as i64 - padding, inner as i64);
        let i = if i < 0 { -i } else { i };
        (if i >= n { 2 * n - 2 - i } else { i }) as u32
    };
    let mut input_tensor = Array4::<f32>::zeros((1, 3, size, size));
    for y in 0..size {
        let src_y = reflect(y);
        for x in 0..size {
            let pixel = resized_rgb.get_pixel(reflect(x), src_y);
            for c in 0..3 {
                input_tensor[[0, c, y, x]] = pixel[c] as f32 / 127.5 - 1.0;
            }
        }
    }

    let input = Tensor::from_array(input_tensor)?;
    encoder_session.lock().unwrap().run(|session| {
        let outputs = session.run(ort::inputs!["image" => &input])?;
        let extract = |name: &str| -> Result<Array<f32, IxDyn>> {
            Ok(outputs[name].try_extract_array::<f32>()?.to_owned())
        };

        Ok(Esam3Features {
            path_hash: String::new(),
            fpn: [extract("fpn_0")?, extract("fpn_1")?, extract("fpn_2")?],
            pos: extract("pos_2")?,
        })
    })
}

fn run_esam3_queries<T>(
    decoder_session: &Mutex<ModelSession>,
    features: &Esam3Features,
    prompt: &Esam3Prompt,
    read: impl Fn(Vec<f32>, ArrayViewD<f32>, ArrayViewD<f32>) -> T,
) -> Result<T> {
    let exemplar_boxes = Tensor::from_array(Array::<f32, _>::zeros((ESAM3_EXEMPLAR_SLOTS, 1, 4)))?;
    let exemplar_labels = Tensor::from_array(Array::<i64, _>::zeros((ESAM3_EXEMPLAR_SLOTS, 1)))?;
    let exemplar_mask = Tensor::from_array(Array::<f32, _>::ones((1, ESAM3_EXEMPLAR_SLOTS)))?;

    decoder_session.lock().unwrap().run(|session| {
        let outputs = session.run(ort::inputs![
            "fpn_0" => TensorRef::from_array_view(&features.fpn[0])?,
            "fpn_1" => TensorRef::from_array_view(&features.fpn[1])?,
            "fpn_2" => TensorRef::from_array_view(&features.fpn[2])?,
            "pos_2" => TensorRef::from_array_view(&features.pos)?,
            "language_features" => TensorRef::from_array_view(&prompt.features)?,
            "language_padding" => TensorRef::from_array_view(&prompt.padding)?,
            "exemplar_boxes" => &exemplar_boxes,
            "exemplar_labels" => &exemplar_labels,
            "exemplar_mask" => &exemplar_mask,
        ])?;

        let presence = outputs["presence_logit"]
            .try_extract_array::<f32>()?
            .iter()
            .next()
            .map_or(0.0, |&v| sigmoid(v));
        let scores = outputs["pred_logits"]
            .try_extract_array::<f32>()?
            .iter()
            .map(|&logit| sigmoid(logit) * presence)
            .collect();
        Ok(read(
            scores,
            outputs["pred_boxes"].try_extract_array::<f32>()?,
            outputs["pred_masks"].try_extract_array::<f32>()?,
        ))
    })
}

pub fn run_esam3_boxes(
    decoder_session: &Mutex<ModelSession>,
    features: &Esam3Features,
    prompt: &Esam3Prompt,
    score_threshold: f32,
) -> Result<Vec<(f32, [f32; 4])>> {
    let mut detections =
        run_esam3_queries(decoder_session, features, prompt, |scores, boxes, _| {
            scores
                .iter()
                .enumerate()
                .filter(|&(_, &score)| score > score_threshold)
                .map(|(query, &score)| {
                    let size = ESAM3_INPUT_SIZE as f32;
                    let padding = ESAM3_INPUT_PADDING as f32;
                    let inner = size - 2.0 * padding;
                    let [cx, cy, w, h]: [f32; 4] = std::array::from_fn(|i| {
                        let v = boxes[[0, query, i]] * size;
                        if i < 2 {
                            (v - padding) / inner
                        } else {
                            v / inner
                        }
                    });
                    (
                        score,
                        [cx - w / 2.0, cy - h / 2.0, cx + w / 2.0, cy + h / 2.0],
                    )
                })
                .collect::<Vec<_>>()
        })?;
    detections.sort_by(|a, b| b.0.total_cmp(&a.0));
    Ok(detections)
}

pub fn run_esam3_decoder(
    decoder_session: &Mutex<ModelSession>,
    features: &Esam3Features,
    prompt: &Esam3Prompt,
    image: &DynamicImage,
    score_threshold: f32,
    refine_eps: f32,
) -> Result<Option<GrayImage>> {
    let (coarse_mask, mask_w, mask_h) =
        run_esam3_queries(decoder_session, features, prompt, |scores, _, masks| {
            let (mask_h, mask_w) = (masks.shape()[2], masks.shape()[3]);
            let mut coarse_mask: Option<Vec<f32>> = None;
            for (query, &score) in scores.iter().enumerate() {
                if score <= score_threshold {
                    continue;
                }
                let combined = coarse_mask.get_or_insert_with(|| vec![0.0; mask_h * mask_w]);
                let query_mask = masks.slice(s![0, query, .., ..]);
                for (out, &value) in combined.iter_mut().zip(query_mask.iter()) {
                    *out = out.max(sigmoid(value));
                }
            }
            (coarse_mask, mask_w, mask_h)
        })?;

    let Some(coarse_mask) = coarse_mask else {
        return Ok(None);
    };

    let coarse_mask = GrayImage::from_raw(
        mask_w as u32,
        mask_h as u32,
        coarse_mask
            .iter()
            .map(|&v| {
                let v = ((v - ESAM3_MASK_LOW) / (ESAM3_MASK_HIGH - ESAM3_MASK_LOW)).clamp(0.0, 1.0);
                (v * 255.0).round() as u8
            })
            .collect(),
    )
    .ok_or_else(|| anyhow::anyhow!("Failed to create mask from EfficientSAM3 output"))?;

    let input_mask = imageops::resize(
        &coarse_mask,
        ESAM3_INPUT_SIZE,
        ESAM3_INPUT_SIZE,
        FilterType::Triangle,
    );
    let inner = ESAM3_INPUT_SIZE - 2 * ESAM3_INPUT_PADDING;
    let image_mask = imageops::crop_imm(
        &input_mask,
        ESAM3_INPUT_PADDING,
        ESAM3_INPUT_PADDING,
        inner,
        inner,
    )
    .to_image();

    let (orig_width, orig_height) = image.dimensions();
    let scale = (ESAM3_REFINE_SIZE as f32 / orig_width.max(orig_height) as f32).min(1.0);
    let refine_w = ((orig_width as f32 * scale).round() as u32).max(1);
    let refine_h = ((orig_height as f32 * scale).round() as u32).max(1);
    let refine_mask = imageops::resize(&image_mask, refine_w, refine_h, FilterType::Triangle);

    Ok(Some(fast_color_guided_filter(
        &image.to_rgb8(),
        &refine_mask,
        ESAM3_REFINE_RADIUS,
        refine_eps,
    )))
}
