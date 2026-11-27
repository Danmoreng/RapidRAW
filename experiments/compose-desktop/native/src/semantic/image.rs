use anyhow::{Result, ensure};
use image::{RgbImage, imageops};

const PATCH: u32 = 16;
const POOL: u32 = 3;
const SOFT_TOKENS: u32 = 280;
const ALIGNMENT: u32 = PATCH * POOL;
pub(super) const PATCHES: usize = (SOFT_TOKENS * POOL * POOL) as usize;
pub(super) const RGB_PER_PATCH: usize = (PATCH * PATCH * 3) as usize;

pub(super) struct ImageTensors {
    pub pixels: Vec<f32>,
    pub positions: Vec<i64>,
    pub tokens: usize,
}

// Gemma4ImageProcessor geometry. Align both sides to one full pooling block.
// https://github.com/huggingface/transformers/blob/main/src/transformers/models/gemma4/image_processing_gemma4.py
fn target_size(width: u32, height: u32) -> Result<(u32, u32)> {
    ensure!(width != 0 && height != 0, "The embedding image is empty.");
    let budget = (PATCHES as f64) * f64::from(PATCH * PATCH);
    let scale = (budget / (f64::from(width) * f64::from(height))).sqrt();
    let size =
        |value: u32| (f64::from(value) * scale / f64::from(ALIGNMENT)).floor() as u32 * ALIGNMENT;
    let (w, h) = (size(width), size(height));
    Ok(match (w, h) {
        (0, _) => (ALIGNMENT, (height / width).min(SOFT_TOKENS) * ALIGNMENT),
        (_, 0) => ((width / height).min(SOFT_TOKENS) * ALIGNMENT, ALIGNMENT),
        _ => (w, h),
    })
}

pub(super) fn prepare(rgb: &RgbImage) -> Result<ImageTensors> {
    let (width, height) = target_size(rgb.width(), rgb.height())?;
    if (width, height) == rgb.dimensions() {
        return pack(rgb);
    }
    pack(&imageops::resize(
        rgb,
        width,
        height,
        imageops::FilterType::CatmullRom,
    ))
}

fn pack(rgb: &RgbImage) -> Result<ImageTensors> {
    let (width, height) = rgb.dimensions();
    let (columns, rows) = (width / PATCH, height / PATCH);
    let count = (columns * rows) as usize;
    ensure!(
        width.is_multiple_of(ALIGNMENT)
            && height.is_multiple_of(ALIGNMENT)
            && (1..=PATCHES).contains(&count),
        "The image does not fit the model patch budget."
    );
    let mut pixels = vec![0.0; PATCHES * RGB_PER_PATCH];
    let mut positions = vec![-1; PATCHES * 2];
    let input = rgb.as_raw();
    let stride = width as usize * 3;
    for patch_y in 0..rows {
        for patch_x in 0..columns {
            let index = (patch_y * columns + patch_x) as usize;
            positions[index * 2] = i64::from(patch_x);
            positions[index * 2 + 1] = i64::from(patch_y);
            let pixel = (patch_y * PATCH) as usize * stride + (patch_x * PATCH) as usize * 3;
            let patch = &mut pixels[index * RGB_PER_PATCH..(index + 1) * RGB_PER_PATCH];
            for (row, out) in patch.chunks_exact_mut(PATCH as usize * 3).enumerate() {
                let start = pixel + row * stride;
                for (dest, sample) in out
                    .iter_mut()
                    .zip(&input[start..start + PATCH as usize * 3])
                {
                    *dest = f32::from(*sample) * (1.0 / 255.0);
                }
            }
        }
    }
    Ok(ImageTensors {
        pixels,
        positions,
        tokens: count / (POOL * POOL) as usize,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reference_sizes_and_patch_order() {
        assert_eq!(target_size(6960, 4640).unwrap(), (960, 624));
        assert_eq!(target_size(4640, 6960).unwrap(), (624, 960));
        assert_eq!(target_size(500, 500).unwrap(), (768, 768));
        assert_eq!(target_size(1, 100000).unwrap(), (48, 13440));
        assert!(target_size(0, 100).is_err());

        let image = RgbImage::from_fn(48, 48, |x, y| image::Rgb([x as u8, y as u8, 255]));
        let tensors = pack(&image).unwrap();
        assert_eq!(tensors.tokens, 1);
        assert_eq!(&tensors.positions[..8], &[0, 0, 1, 0, 2, 0, 0, 1]);
        assert!(tensors.positions[18..].iter().all(|&value| value == -1));
        assert_eq!(
            &tensors.pixels[..6],
            &[0.0, 0.0, 1.0, 1.0 / 255.0, 0.0, 1.0]
        );
        assert_eq!(tensors.pixels[RGB_PER_PATCH], 16.0 / 255.0);
        assert!(
            tensors.pixels[9 * RGB_PER_PATCH..]
                .iter()
                .all(|&value| value == 0.0)
        );
    }
}
