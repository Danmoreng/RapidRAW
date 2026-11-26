use image::DynamicImage;
use rayon::prelude::*;

pub fn into_rgb32f_parallel(image: DynamicImage) -> image::Rgb32FImage {
    match image {
        DynamicImage::ImageRgba32F(rgba) => {
            let (w, h) = rgba.dimensions();
            let mut rgb = vec![0.0f32; (w as usize) * (h as usize) * 3];
            rgb.par_chunks_exact_mut(3)
                .zip(rgba.as_raw().par_chunks_exact(4))
                .for_each(|(dst, src)| dst.copy_from_slice(&src[..3]));
            image::ImageBuffer::from_raw(w, h, rgb).expect("RGB buffer matches image dimensions")
        }
        other => other.into_rgb32f(),
    }
}
