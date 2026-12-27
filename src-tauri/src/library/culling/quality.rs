use super::FittedFace;
use image::GrayImage;

pub(super) const ANALYSIS_DIM: u32 = 720;
pub(super) const FACE_DIM: u32 = 2048;
const FOCUS_TILE: u32 = 48;
const FOCUS_PEAK_SHARE: usize = 10;
const MIN_FACE_SHARE: f32 = 0.04;
const MAIN_FACE_SHARE: f32 = 0.4;
pub(super) const EYES_CLOSED_RATIO: f32 = 0.16;

fn laplacian_variance(image: &GrayImage, x0: u32, y0: u32, width: u32, height: u32) -> f64 {
    if width < 3 || height < 3 {
        return 0.0;
    }
    let stride = image.width() as usize;
    let pixels = image.as_raw();
    let (mut sum, mut sum_sq) = (0i64, 0i64);
    for y in (y0 + 1) as usize..(y0 + height - 1) as usize {
        let row = y * stride;
        for i in row + x0 as usize + 1..row + (x0 + width) as usize - 1 {
            let value = pixels[i - stride] as i64
                + pixels[i + stride] as i64
                + pixels[i - 1] as i64
                + pixels[i + 1] as i64
                - 4 * pixels[i] as i64;
            sum += value;
            sum_sq += value * value;
        }
    }
    let count = ((width - 2) * (height - 2)) as f64;
    let mean = sum as f64 / count;
    sum_sq as f64 / count - mean * mean
}

pub(super) fn peak_focus(image: &GrayImage) -> f64 {
    let (width, height) = image.dimensions();
    let tile = FOCUS_TILE.min(width).min(height).max(1);
    let mut tiles: Vec<f64> = (0..height / tile)
        .flat_map(|ty| {
            (0..width / tile)
                .map(move |tx| laplacian_variance(image, tx * tile, ty * tile, tile, tile))
        })
        .collect();
    if tiles.is_empty() {
        return 0.0;
    }
    tiles.sort_by(|a, b| b.total_cmp(a));
    let peak = (tiles.len() / FOCUS_PEAK_SHARE).max(1);
    tiles[..peak].iter().sum::<f64>() / peak as f64
}

pub(super) fn exposure_metric(image: &GrayImage) -> f64 {
    let pixels = image.as_raw();
    if pixels.is_empty() {
        return 0.0;
    }
    let clipped = pixels.iter().filter(|p| !(5..250).contains(*p)).count();
    (1.0 - clipped as f64 / pixels.len() as f64 * 5.0).max(0.0)
}

pub(super) fn normalized_focus(variance: f64) -> f64 {
    ((variance + 1.0).log10() / 3.5).min(1.0)
}

pub(super) fn main_faces(faces: &[FittedFace], short_side: f32) -> Vec<&FittedFace> {
    let largest = faces.iter().map(FittedFace::size).fold(0.0, f32::max);
    faces
        .iter()
        .filter(|face| {
            face.size() >= MIN_FACE_SHARE * short_side && face.size() >= MAIN_FACE_SHARE * largest
        })
        .collect()
}

pub(super) fn eye_focus(gray: &GrayImage, face: &FittedFace) -> f64 {
    let (min, max) = face.eye_bounds();
    let (width, height) = gray.dimensions();
    let clamp = |v: f32, limit: u32| (v.max(0.0) as u32).min(limit);
    let (x0, y0) = (clamp(min[0], width), clamp(min[1], height));
    let (x1, y1) = (clamp(max[0], width), clamp(max[1], height));
    laplacian_variance(gray, x0, y0, x1.saturating_sub(x0), y1.saturating_sub(y0))
}
