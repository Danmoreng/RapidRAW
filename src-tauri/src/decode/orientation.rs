use image::{DynamicImage, Rgb32FImage};
use rawler::decoders::Orientation;
use rayon::prelude::*;

pub fn apply_orientation(image: DynamicImage, orientation: Orientation) -> DynamicImage {
    if let DynamicImage::ImageRgb32F(buffer) = &image
        && !matches!(orientation, Orientation::Normal | Orientation::Unknown)
    {
        return DynamicImage::ImageRgb32F(orient_rgb32f(buffer, orientation));
    }
    match orientation {
        Orientation::Normal | Orientation::Unknown => image,
        Orientation::HorizontalFlip => image.fliph(),
        Orientation::Rotate180 => image.rotate180(),
        Orientation::VerticalFlip => image.flipv(),
        Orientation::Transpose => image.rotate90().fliph(),
        Orientation::Rotate90 => image.rotate90(),
        Orientation::Transverse => image.rotate270().fliph(),
        Orientation::Rotate270 => image.rotate270(),
    }
}

fn orient_rgb32f(src: &Rgb32FImage, orientation: Orientation) -> Rgb32FImage {
    let width = src.width() as usize;
    let data = src.as_raw();
    oriented_rgb32f(width, src.height() as usize, orientation, |x, y| {
        let i = (y * width + x) * 3;
        [data[i], data[i + 1], data[i + 2]]
    })
}

pub fn oriented_rgb32f(
    width: usize,
    height: usize,
    orientation: Orientation,
    pixel: impl Fn(usize, usize) -> [f32; 3] + Sync,
) -> Rgb32FImage {
    fn remap(
        out_w: usize,
        out_h: usize,
        pixel: impl Fn(usize, usize) -> [f32; 3] + Sync,
    ) -> Rgb32FImage {
        const BAND: usize = 16;
        let mut out = vec![0.0f32; out_w * out_h * 3];
        out.par_chunks_mut(out_w * 3 * BAND)
            .enumerate()
            .for_each(|(band, chunk)| {
                let y0 = band * BAND;
                let rows = chunk.len() / (out_w * 3);
                for x in 0..out_w {
                    for dy in 0..rows {
                        let d = (dy * out_w + x) * 3;
                        chunk[d..d + 3].copy_from_slice(&pixel(x, y0 + dy));
                    }
                }
            });
        Rgb32FImage::from_raw(out_w as u32, out_h as u32, out).unwrap()
    }

    let (w, h) = (width, height);
    match orientation {
        Orientation::Normal | Orientation::Unknown => remap(w, h, pixel),
        Orientation::HorizontalFlip => remap(w, h, |x, y| pixel(w - 1 - x, y)),
        Orientation::Rotate180 => remap(w, h, |x, y| pixel(w - 1 - x, h - 1 - y)),
        Orientation::VerticalFlip => remap(w, h, |x, y| pixel(x, h - 1 - y)),
        Orientation::Transpose => remap(h, w, |x, y| pixel(y, x)),
        Orientation::Rotate90 => remap(h, w, |x, y| pixel(y, h - 1 - x)),
        Orientation::Transverse => remap(h, w, |x, y| pixel(w - 1 - y, h - 1 - x)),
        Orientation::Rotate270 => remap(h, w, |x, y| pixel(w - 1 - y, x)),
    }
}
