use rayon::prelude::*;

pub struct WaveformData {
    pub rgb: Vec<u8>,
    pub luma: Vec<u8>,
    pub parade: Vec<u8>,
    pub vectorscope: Vec<u8>,
    pub width: u32,
    pub height: u32,
}

const WAVEFORM_W: usize = 256;

const WAVEFORM_H: usize = 256;

const WAVEFORM_MAX_BANDS: usize = 16;

struct WaveformBins {
    red: Vec<u64>,
    green: Vec<u64>,
    blue: Vec<u64>,
    luma: Vec<u64>,
    parade: Vec<u64>,
    vector: Vec<u64>,
}

impl WaveformBins {
    fn new(do_rgb: bool, do_luma: bool, do_parade: bool, do_vectorscope: bool) -> Self {
        let bins = |enabled: bool| {
            if enabled {
                vec![0u64; WAVEFORM_W * WAVEFORM_H]
            } else {
                vec![]
            }
        };
        Self {
            red: bins(do_rgb),
            green: bins(do_rgb),
            blue: bins(do_rgb),
            luma: bins(do_luma),
            parade: bins(do_parade),
            vector: bins(do_vectorscope),
        }
    }

    fn merge(mut self, other: Self) -> Self {
        for (a, b) in [
            (&mut self.red, &other.red),
            (&mut self.green, &other.green),
            (&mut self.blue, &other.blue),
            (&mut self.luma, &other.luma),
            (&mut self.parade, &other.parade),
            (&mut self.vector, &other.vector),
        ] {
            for (a_bin, b_bin) in a.iter_mut().zip(b.iter()) {
                *a_bin += b_bin;
            }
        }
        self
    }
}

pub struct ScopeFrame<'a> {
    pub rgba: &'a [u8],
    pub width: u32,
    pub height: u32,
    pub row_stride: usize,
    pub peak: f32,
    /// Tightly packed source coverage, independent of RGBA, with u16::MAX representing one sample.
    pub weights: Option<&'a [u16]>,
}

pub struct ScopeAnalysis {
    pub planes: WaveformData,
    /// RGB waveform channels, luma waveform, parade and vectorscope, before display normalization.
    #[allow(
        dead_code,
        reason = "The standalone Compose sampler reports the totals."
    )]
    pub counts: [f64; 6],
}

pub fn analyze_waveform(
    frame: &ScopeFrame<'_>,
    active_channel: Option<&str>,
) -> Result<ScopeAnalysis, String> {
    const W: usize = WAVEFORM_W;
    const H: usize = WAVEFORM_H;

    let (orig_w, orig_h) = (frame.width, frame.height);
    if orig_w == 0 || orig_h == 0 {
        return Err("Image has zero dimensions.".to_string());
    }
    let pixel_count = (orig_w as usize).checked_mul(orig_h as usize);
    let row_len = (orig_w as usize)
        .checked_mul(4)
        .ok_or("Invalid scope row width.")?;
    let required = frame
        .row_stride
        .checked_mul(orig_h as usize - 1)
        .and_then(|offset| offset.checked_add(row_len));
    if frame.row_stride < row_len
        || required.is_none_or(|n| n > frame.rgba.len())
        || frame
            .weights
            .is_some_and(|weights| Some(weights.len()) != pixel_count)
    {
        return Err("Invalid scope frame layout.".to_string());
    }
    let unit: f64 = if frame.weights.is_some() {
        u16::MAX.into()
    } else {
        1.0
    };

    let do_rgb = active_channel.is_none() || active_channel == Some("rgb");
    let do_luma =
        active_channel.is_none() || active_channel == Some("luma") || active_channel == Some("rgb");
    let do_parade = active_channel.is_none() || active_channel == Some("parade");
    let do_vectorscope = active_channel.is_none() || active_channel == Some("vectorscope");

    let x_scale = W as f32 / orig_w as f32;
    let mut x_buckets = vec![0usize; orig_w as usize];

    let mut x_buckets_parade_r = vec![0usize; orig_w as usize];
    let mut x_buckets_parade_g = vec![0usize; orig_w as usize];
    let mut x_buckets_parade_b = vec![0usize; orig_w as usize];

    for x in 0..(orig_w as usize) {
        x_buckets[x] = ((x as f32 * x_scale) as usize).min(W - 1);
        if do_parade {
            let relative_x = x as f32 / orig_w as f32;
            x_buckets_parade_r[x] = (relative_x * 82.0) as usize % 82;
            x_buckets_parade_g[x] = 87 + (relative_x * 82.0) as usize % 82;
            x_buckets_parade_b[x] = 174 + (relative_x * 82.0) as usize % 82;
        }
    }

    let peak = frame.peak;
    let process_pixel =
        |bins: &mut WaveformBins, r: u8, g: u8, b: u8, out_x: usize, orig_x: usize, weight: u64| {
            if do_rgb {
                bins.red[(255 - r as usize) * W + out_x] += weight;
                bins.green[(255 - g as usize) * W + out_x] += weight;
                bins.blue[(255 - b as usize) * W + out_x] += weight;
            }
            if do_luma {
                let l = ((r as u32 * 218 + g as u32 * 732 + b as u32 * 74) >> 10).min(255) as usize;
                bins.luma[(255 - l) * W + out_x] += weight;
            }
            if do_parade {
                bins.parade[(255 - r as usize) * W + x_buckets_parade_r[orig_x]] += weight;
                bins.parade[(255 - g as usize) * W + x_buckets_parade_g[orig_x]] += weight;
                bins.parade[(255 - b as usize) * W + x_buckets_parade_b[orig_x]] += weight;
            }
            if do_vectorscope {
                let [r_f, g_f, b_f] = [r, g, b].map(|c| (c as f32 * peak).min(255.0));

                let mut cb = (-0.1146 * r_f - 0.3854 * g_f + 0.5 * b_f) * 0.836;
                let mut cr = (0.5 * r_f - 0.4542 * g_f - 0.0458 * b_f) * 0.836;

                let dist_sq = cb * cb + cr * cr;
                if dist_sq > 16129.0 {
                    let scale = 127.0 / dist_sq.sqrt();
                    cb *= scale;
                    cr *= scale;
                }

                let vx = (cb + 128.0).clamp(0.0, 255.0) as usize;
                let vy = (128.0 - cr).clamp(0.0, 255.0) as usize;
                bins.vector[vy * W + vx] += weight;
            }
        };

    let height = orig_h as usize;
    let bands = rayon::current_num_threads()
        .clamp(1, WAVEFORM_MAX_BANDS)
        .min(height);
    let rows_per_band = height.div_ceil(bands);
    let bins = (0..bands)
        .into_par_iter()
        .map(|band| {
            let mut bins = WaveformBins::new(do_rgb, do_luma, do_parade, do_vectorscope);
            for y in band * rows_per_band..((band + 1) * rows_per_band).min(height) {
                let start = y * frame.row_stride;
                let row = frame.rgba[start..start + row_len].as_chunks::<4>().0;
                for (x, px) in row.iter().enumerate() {
                    let weight = frame
                        .weights
                        .map_or(1, |w| u64::from(w[y * orig_w as usize + x]));
                    if weight != 0 {
                        process_pixel(&mut bins, px[0], px[1], px[2], x_buckets[x], x, weight);
                    }
                }
            }
            bins
        })
        .reduce_with(WaveformBins::merge)
        .unwrap_or_else(|| WaveformBins::new(do_rgb, do_luma, do_parade, do_vectorscope));
    let WaveformBins {
        red: red_bins,
        green: green_bins,
        blue: blue_bins,
        luma: luma_bins,
        parade: parade_bins,
        vector: vector_bins,
    } = bins;
    let counts = [
        &red_bins,
        &green_bins,
        &blue_bins,
        &luma_bins,
        &parade_bins,
        &vector_bins,
    ]
    .map(|bins| bins.iter().sum::<u64>() as f64 / unit);
    let build_lut = |bins: &[u64], do_calc: bool| {
        let max_val = if do_calc {
            bins.iter().copied().max().unwrap_or(0)
        } else {
            0
        };
        let max_count = (max_val as f64 / unit) as f32;
        let scale = 255.0 / (1.0 + max_count).ln();
        let log_value = move |v: u64| {
            if v == 0 {
                0
            } else {
                ((1.0 + (v as f64 / unit) as f32).ln() * scale) as u8
            }
        };
        let lut: Vec<u8> = (0..=max_val.min(1023)).map(log_value).collect();
        move |v: u64| lut.get(v as usize).copied().unwrap_or_else(|| log_value(v))
    };

    let lut_r = build_lut(&red_bins, do_rgb);
    let lut_g = build_lut(&green_bins, do_rgb);
    let lut_b = build_lut(&blue_bins, do_rgb);
    let lut_l = build_lut(&luma_bins, do_luma);
    let lut_p = build_lut(&parade_bins, do_parade);
    let lut_v = build_lut(&vector_bins, do_vectorscope);

    let pixel_count = W * H;
    let byte_count = pixel_count * 4;

    let mut rgba_rgb = if do_rgb {
        vec![0u8; byte_count]
    } else {
        vec![]
    };
    let mut rgba_luma = if do_luma {
        vec![0u8; byte_count]
    } else {
        vec![]
    };
    let mut rgba_parade = if do_parade {
        vec![0u8; byte_count]
    } else {
        vec![]
    };
    let mut rgba_vector = if do_vectorscope {
        vec![0u8; byte_count]
    } else {
        vec![]
    };

    for i in 0..pixel_count {
        let x = i % W;
        let y = i / W;
        let off = i * 4;

        if do_rgb {
            let r = lut_r(red_bins[i]);
            let g = lut_g(green_bins[i]);
            let b = lut_b(blue_bins[i]);
            if r > 0 || g > 0 || b > 0 {
                rgba_rgb[off] = r;
                rgba_rgb[off + 1] = g;
                rgba_rgb[off + 2] = b;
                rgba_rgb[off + 3] = r.max(g).max(b);
            }
        }

        if do_luma && luma_bins[i] > 0 {
            let l = lut_l(luma_bins[i]);
            rgba_luma[off] = 255;
            rgba_luma[off + 1] = 255;
            rgba_luma[off + 2] = 255;
            rgba_luma[off + 3] = l;
        }

        if do_parade && parade_bins[i] > 0 {
            let bright = lut_p(parade_bins[i]);
            if x < 82 {
                rgba_parade[off] = 255;
                rgba_parade[off + 3] = bright;
            } else if (87..169).contains(&x) {
                rgba_parade[off + 1] = 255;
                rgba_parade[off + 3] = bright;
            } else if x >= 174 {
                rgba_parade[off + 2] = 255;
                rgba_parade[off + 3] = bright;
            }
        }

        if do_vectorscope {
            let val = vector_bins[i];

            let dx = x as f32 - 128.0;
            let dy = 128.0 - y as f32;
            let min_d = dx.abs().min(dy.abs());
            let dist = (dx * dx + dy * dy).sqrt();

            if val > 0 {
                let bright = lut_v(val);

                let y_mid = 128.0;
                rgba_vector[off] = (y_mid + 1.402 * (dy / 0.836)).clamp(0.0, 255.0) as u8;
                rgba_vector[off + 1] = (y_mid - 0.344136 * (dx / 0.836) - 0.714136 * (dy / 0.836))
                    .clamp(0.0, 255.0) as u8;
                rgba_vector[off + 2] = (y_mid + 1.772 * (dx / 0.836)).clamp(0.0, 255.0) as u8;
                rgba_vector[off + 3] = bright;
            } else if min_d <= 1.0 {
                let alpha = (40.0 - min_d * 30.0).clamp(0.0, 255.0) as u8;
                rgba_vector[off] = 255;
                rgba_vector[off + 1] = 255;
                rgba_vector[off + 2] = 255;
                rgba_vector[off + 3] = alpha;
            } else if (dist - 127.0).abs() < 0.8 || (dist - 64.0).abs() < 0.8 {
                rgba_vector[off] = 255;
                rgba_vector[off + 1] = 255;
                rgba_vector[off + 2] = 255;
                rgba_vector[off + 3] = 15;
            } else if dx < 0.0 && dy > 0.0 && (dy + 1.53 * dx).abs() < 1.0 {
                rgba_vector[off] = 255;
                rgba_vector[off + 1] = 200;
                rgba_vector[off + 2] = 150;
                rgba_vector[off + 3] = 120;
            }
        }
    }

    Ok(ScopeAnalysis {
        planes: WaveformData {
            rgb: rgba_rgb,
            luma: rgba_luma,
            parade: rgba_parade,
            vectorscope: rgba_vector,
            width: W as u32,
            height: H as u32,
        },
        counts,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn analyze(
        rgba: &[u8],
        width: u32,
        height: u32,
        row_stride: usize,
        weights: Option<&[u16]>,
    ) -> ScopeAnalysis {
        analyze_waveform(
            &ScopeFrame {
                rgba,
                width,
                height,
                row_stride,
                peak: 1.0,
                weights,
            },
            None,
        )
        .unwrap()
    }

    #[test]
    fn padded_grey_ramp_keeps_waveform_and_neutral_vector() {
        let ramp: Vec<u8> = (0..=255)
            .flat_map(|value| [value, value, value, 255])
            .collect();
        let mut padded = ramp.clone();
        padded.extend([17, 211, 129, 93, 8]);
        padded.extend(&ramp);
        let reference = analyze(&ramp.repeat(2), 256, 2, 1024, None);
        let result = analyze(&padded, 256, 2, 1029, None);
        assert_eq!(result.planes.rgb, reference.planes.rgb);
        assert_eq!(result.planes.luma, reference.planes.luma);
        assert_eq!(result.planes.parade, reference.planes.parade);
        assert_eq!(result.planes.vectorscope, reference.planes.vectorscope);
        for value in 0..256 {
            let bin = (255 - value) * 256 + value;
            assert!(result.planes.luma[bin * 4 + 3] > 200);
        }
        assert!(result.planes.vectorscope[(128 * 256 + 128) * 4 + 3] > 200);
        assert_eq!(result.counts, [512.0, 512.0, 512.0, 512.0, 1536.0, 512.0]);
    }

    #[test]
    fn primary_bars_and_coverage_preserve_signal_counts() {
        let image = [255, 0, 0, 255, 0, 255, 0, 255, 0, 0, 255, 255];
        let full = analyze(&image, 3, 1, 12, Some(&[u16::MAX; 3]));
        assert_eq!(full.planes.parade[0], 255);
        assert_eq!(full.planes.parade[(87 + 82 / 3) * 4 + 1], 255);
        assert_eq!(full.planes.parade[(174 + 82 * 2 / 3) * 4 + 2], 255);
        let whole = analyze(&image, 3, 1, 12, None);
        assert_eq!(full.planes.parade, whole.planes.parade);
        assert_eq!(full.counts, whole.counts);
        let empty = analyze(&image, 3, 1, 12, Some(&[0; 3]));
        assert_eq!(empty.counts, [0.0; 6]);
        let half = analyze(&image, 3, 1, 12, Some(&[32768; 3]));
        let ratio = 32768.0 / 65535.0;
        assert!(
            half.counts
                .iter()
                .zip(full.counts)
                .all(|(&half, full)| (half - full * ratio).abs() < 1e-12)
        );
    }
}
