use crate::render::color_space::working_luma;
use half::{f16, slice::HalfFloatSliceExt};
use image::Rgb32FImage;
use rayon::prelude::*;

const HALF_CHUNK: usize = 3 * 16 * 1024;

pub(crate) fn restore_source(denoised: &mut Rgb32FImage, source: &Rgb32FImage) {
    denoised
        .par_iter_mut()
        .zip(source.as_raw().par_iter())
        .for_each(|(dn, &src)| *dn += (src - 1.0).max(0.0));
    restore_low_frequencies(denoised, source);
}

pub fn blend_into(out: &mut [f32], denoised: &[f16], (amount, detail): (f32, f32)) {
    let luma_keep = 1.0 - amount * (1.0 - detail);
    let chroma_keep = 1.0 - amount;
    let [luma_r, luma_g, luma_b] = working_luma();

    out.par_chunks_mut(HALF_CHUNK)
        .zip(denoised.par_chunks(HALF_CHUNK))
        .for_each(|(chunk, dn_chunk)| {
            let mut dn_values = vec![0.0f32; dn_chunk.len()];
            dn_chunk.convert_to_f32_slice(&mut dn_values);
            for (px, dn) in chunk
                .as_chunks_mut::<3>()
                .0
                .iter_mut()
                .zip(dn_values.as_chunks::<3>().0)
            {
                let r = [px[0] - dn[0], px[1] - dn[1], px[2] - dn[2]];
                let r_luma = luma_r * r[0] + luma_g * r[1] + luma_b * r[2];
                for c in 0..3 {
                    px[c] = dn[c] + chroma_keep * (r[c] - r_luma) + luma_keep * r_luma;
                }
            }
        });
}

pub(crate) const LOW_BLOCK: usize = 16;

pub(crate) fn restore_low_frequencies(denoised: &mut Rgb32FImage, source: &Rgb32FImage) {
    let (w, h) = (source.width() as usize, source.height() as usize);
    restore_means(denoised, w, h, block_means(source, w, h), |_| 1.0);
}

pub(crate) fn block_means(image: &[f32], w: usize, h: usize) -> Vec<Vec<f32>> {
    let (sw, sh) = (w.div_ceil(LOW_BLOCK), h.div_ceil(LOW_BLOCK));
    (0..3)
        .map(|c| {
            let mut plane = vec![0.0f32; sw * sh];
            plane
                .par_chunks_exact_mut(sw)
                .enumerate()
                .for_each(|(sy, row)| {
                    let y_range = sy * LOW_BLOCK..((sy + 1) * LOW_BLOCK).min(h);
                    for (sx, out) in row.iter_mut().enumerate() {
                        let x_range = sx * LOW_BLOCK..((sx + 1) * LOW_BLOCK).min(w);
                        let mut acc = 0.0f32;
                        for y in y_range.clone() {
                            for x in x_range.clone() {
                                acc += image[(y * w + x) * 3 + c];
                            }
                        }
                        *out = acc / (y_range.len() * x_range.len()) as f32;
                    }
                });
            plane
        })
        .collect()
}

pub(crate) fn restore_means(
    image: &mut [f32],
    w: usize,
    h: usize,
    before: Vec<Vec<f32>>,
    weight: impl Fn(&[f32]) -> f32 + Sync,
) {
    let after = block_means(image, w, h);
    let drift = before
        .into_iter()
        .zip(after)
        .map(|(mut b, a)| {
            b.iter_mut().zip(a).for_each(|(b, a)| *b -= a);
            b
        })
        .collect();
    add_low_frequencies(image, w, h, drift, weight);
}

pub(crate) fn add_low_frequencies(
    image: &mut [f32],
    w: usize,
    h: usize,
    mut planes: Vec<Vec<f32>>,
    weight: impl Fn(&[f32]) -> f32 + Sync,
) {
    let (sw, sh) = (w.div_ceil(LOW_BLOCK), h.div_ceil(LOW_BLOCK));
    if sw < 2 || sh < 2 {
        return;
    }
    for plane in &mut planes {
        for _ in 0..3 {
            box_filter(plane, sw, sh, 1, 1, 1);
        }
    }
    let taps = |n: usize, cells: usize| {
        (0..n)
            .map(|i| {
                let f = ((i as f32 + 0.5) / n as f32 * cells as f32 - 0.5)
                    .clamp(0.0, (cells - 1) as f32);
                let lo = f as usize;
                (lo, (lo + 1).min(cells - 1), f - lo as f32)
            })
            .collect::<Vec<_>>()
    };
    let (columns, rows) = (taps(w, sw), taps(h, sh));
    image
        .par_chunks_exact_mut(w * 3)
        .zip(rows)
        .for_each(|(row, (y0, y1, wy))| {
            let lines: Vec<Vec<f32>> = planes
                .iter()
                .map(|p| {
                    let (a, b) = (&p[y0 * sw..(y0 + 1) * sw], &p[y1 * sw..(y1 + 1) * sw]);
                    a.iter().zip(b).map(|(a, b)| a + (b - a) * wy).collect()
                })
                .collect();
            for (px, &(x0, x1, wx)) in row.as_chunks_mut::<3>().0.iter_mut().zip(&columns) {
                let k = weight(px);
                if k <= 0.0 {
                    continue;
                }
                for (v, line) in px.iter_mut().zip(&lines) {
                    *v += (line[x0] + (line[x1] - line[x0]) * wx) * k;
                }
            }
        });
}

pub(super) struct BilinearTap {
    i00: usize,
    i10: usize,
    i01: usize,
    i11: usize,
    wx: f32,
    wy: f32,
}

impl BilinearTap {
    #[inline(always)]
    pub(super) fn new(u: f32, v: f32, w: usize, h: usize) -> Self {
        let fx = (u * w as f32 - 0.5).clamp(0.0, (w - 1) as f32);
        let fy = (v * h as f32 - 0.5).clamp(0.0, (h - 1) as f32);
        let (x0, y0) = (fx.floor() as usize, fy.floor() as usize);
        let (x1, y1) = ((x0 + 1).min(w - 1), (y0 + 1).min(h - 1));
        Self {
            i00: y0 * w + x0,
            i10: y0 * w + x1,
            i01: y1 * w + x0,
            i11: y1 * w + x1,
            wx: fx - x0 as f32,
            wy: fy - y0 as f32,
        }
    }

    #[inline(always)]
    pub(super) fn sample(&self, buf: &[f32]) -> f32 {
        let top = buf[self.i00] + (buf[self.i10] - buf[self.i00]) * self.wx;
        let bot = buf[self.i01] + (buf[self.i11] - buf[self.i01]) * self.wx;
        top + (bot - top) * self.wy
    }
}

pub(super) fn box_filter(
    buf: &mut [f32],
    w: usize,
    h: usize,
    ch: usize,
    before: usize,
    after: usize,
) {
    if before + after == 0 || w < 2 || h < 2 {
        return;
    }
    let (rb, ra) = (before as isize, after as isize);
    let inv = 1.0 / (before + after + 1) as f32;
    let wi = w as isize;
    let hi = h as isize;
    let stride = w * ch;

    buf.par_chunks_exact_mut(stride).for_each(|row| {
        let src = row.to_vec();
        let mut sums = vec![0.0f32; ch];
        for i in -rb..=ra {
            let ix = i.clamp(0, wi - 1) as usize;
            for (c, s) in sums.iter_mut().enumerate() {
                *s += src[ix * ch + c];
            }
        }
        for x in 0..w {
            for (c, s) in sums.iter().enumerate() {
                row[x * ch + c] = *s * inv;
            }
            let add = ((x as isize + ra + 1).clamp(0, wi - 1)) as usize;
            let sub = ((x as isize - rb).clamp(0, wi - 1)) as usize;
            for (c, s) in sums.iter_mut().enumerate() {
                *s += src[add * ch + c] - src[sub * ch + c];
            }
        }
    });

    let src = buf.to_vec();
    let threads = rayon::current_num_threads().max(1);
    let block_rows = h.div_ceil(threads).max(1);

    buf.par_chunks_mut(block_rows * stride)
        .enumerate()
        .for_each(|(bi, block)| {
            let y_start = bi * block_rows;
            let rows_here = block.len() / stride;
            let mut sums = vec![0.0f32; stride];

            for i in -rb..=ra {
                let iy = (y_start as isize + i).clamp(0, hi - 1) as usize * stride;
                for (j, s) in sums.iter_mut().enumerate() {
                    *s += src[iy + j];
                }
            }

            for yy in 0..rows_here {
                let y = y_start + yy;
                let base = yy * stride;
                for (j, s) in sums.iter().enumerate() {
                    block[base + j] = *s * inv;
                }
                let add = ((y as isize + ra + 1).clamp(0, hi - 1)) as usize * stride;
                let sub = ((y as isize - rb).clamp(0, hi - 1)) as usize * stride;
                for (j, s) in sums.iter_mut().enumerate() {
                    *s += src[add + j] - src[sub + j];
                }
            }
        });
}
