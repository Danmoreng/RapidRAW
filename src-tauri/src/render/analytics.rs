use crate::render::color_space::{OutputColorSpace, srgb_encode};
use crate::render::scope_analysis::{ScopeFrame, analyze_waveform};
pub use crate::render::scope_analysis::WaveformData;
use rayon::prelude::*;

pub struct HistogramData {
    red: Vec<f32>,
    green: Vec<f32>,
    blue: Vec<f32>,
    luma: Vec<f32>,
}

pub enum AnalyticsPixels {
    Owned(Vec<u8>),
    Mapped(crate::render::gpu::processor::PooledReadback),
}

impl std::ops::Deref for AnalyticsPixels {
    type Target = [u8];

    fn deref(&self) -> &[u8] {
        match self {
            AnalyticsPixels::Owned(data) => data,
            AnalyticsPixels::Mapped(view) => view,
        }
    }
}

pub struct AnalyticsFrame {
    pub data: AnalyticsPixels,
    pub width: u32,
    pub height: u32,
    pub row_stride: usize,
    pub peak: f32,
    pub space: OutputColorSpace,
}

impl AnalyticsFrame {
    pub fn into_srgb(self) -> Self {
        if self.space == OutputColorSpace::Srgb {
            return self;
        }
        let to_linear_srgb = self.space.linear_srgb_decoder();
        let row_stride = self.width as usize * 4;
        let mut data = vec![0u8; row_stride * self.height as usize];
        data.par_chunks_mut(row_stride.max(1))
            .enumerate()
            .for_each(|(y, row)| {
                for (target, source) in row.as_chunks_mut::<4>().0.iter_mut().zip(self.row(y)) {
                    let [r, g, b] = to_linear_srgb([source[0], source[1], source[2]])
                        .map(|c| (srgb_encode(c.clamp(0.0, 1.0)) * 255.0).round() as u8);
                    *target = [r, g, b, source[3]];
                }
            });
        Self {
            data: AnalyticsPixels::Owned(data),
            row_stride,
            space: OutputColorSpace::Srgb,
            ..self
        }
    }

    fn row(&self, y: usize) -> &[[u8; 4]] {
        let start = y * self.row_stride;
        self.data[start..start + self.width as usize * 4]
            .as_chunks::<4>()
            .0
    }
}

pub fn calculate_histogram(frame: &AnalyticsFrame) -> Result<HistogramData, String> {
    let width = frame.width as usize;
    let empty = || [[0u32; 256]; 4];

    let counts = (0..frame.height as usize)
        .into_par_iter()
        .with_min_len(16)
        .fold(empty, |mut acc, y| {
            let first = (y * width) & 1;
            for px in frame.row(y).iter().skip(first).step_by(2) {
                let r = px[0] as usize;
                let g = px[1] as usize;
                let b = px[2] as usize;

                acc[0][r] += 1;
                acc[1][g] += 1;
                acc[2][b] += 1;

                let luma = (r * 218 + g * 732 + b * 74) >> 10;
                acc[3][luma.min(255)] += 1;
            }
            acc
        })
        .reduce(empty, |mut a, b| {
            for (a_channel, b_channel) in a.iter_mut().zip(b.iter()) {
                for (a_bin, b_bin) in a_channel.iter_mut().zip(b_channel.iter()) {
                    *a_bin += b_bin;
                }
            }
            a
        });

    let [mut red, mut green, mut blue, mut luma] =
        counts.map(|channel| channel.map(|c| c as f32).to_vec());

    let smoothing_sigma = 2.0;
    apply_gaussian_smoothing(&mut red, smoothing_sigma);
    apply_gaussian_smoothing(&mut green, smoothing_sigma);
    apply_gaussian_smoothing(&mut blue, smoothing_sigma);
    apply_gaussian_smoothing(&mut luma, smoothing_sigma);

    normalize_histogram_range(&mut red, 0.99);
    normalize_histogram_range(&mut green, 0.99);
    normalize_histogram_range(&mut blue, 0.99);
    normalize_histogram_range(&mut luma, 0.99);

    Ok(HistogramData {
        red,
        green,
        blue,
        luma,
    })
}

fn apply_gaussian_smoothing(histogram: &mut [f32], sigma: f32) {
    if sigma <= 0.0 {
        return;
    }

    let kernel_radius = (sigma * 3.0).ceil() as usize;
    if kernel_radius == 0 || kernel_radius >= histogram.len() {
        return;
    }

    let kernel_size = 2 * kernel_radius + 1;
    let mut kernel = vec![0.0; kernel_size];
    let mut kernel_sum = 0.0;

    let two_sigma_sq = 2.0 * sigma * sigma;
    for (i, kernel_val) in kernel.iter_mut().enumerate() {
        let x = (i as i32 - kernel_radius as i32) as f32;
        let val = (-x * x / two_sigma_sq).exp();
        *kernel_val = val;
        kernel_sum += val;
    }

    if kernel_sum > 0.0 {
        for val in &mut kernel {
            *val /= kernel_sum;
        }
    }

    let original = histogram.to_owned();
    let len = histogram.len();

    for (i, hist_val) in histogram.iter_mut().enumerate() {
        let mut smoothed_val = 0.0;
        for (k, &kernel_val) in kernel.iter().enumerate() {
            let offset = k as i32 - kernel_radius as i32;
            let sample_index = i as i32 + offset;
            let clamped_index = sample_index.clamp(0, len as i32 - 1) as usize;
            smoothed_val += original[clamped_index] * kernel_val;
        }
        *hist_val = smoothed_val;
    }
}

fn normalize_histogram_range(histogram: &mut [f32], percentile_clip: f32) {
    if histogram.is_empty() {
        return;
    }

    let mut sorted_data = histogram.to_owned();
    sorted_data.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));

    let clip_index = ((sorted_data.len() - 1) as f32 * percentile_clip).round() as usize;
    let max_val = sorted_data[clip_index.min(sorted_data.len() - 1)];

    if max_val > 1e-6 {
        let scale_factor = 1.0 / max_val;
        for value in histogram.iter_mut() {
            *value = (*value * scale_factor).min(1.0);
        }
    } else {
        for value in histogram.iter_mut() {
            *value = 0.0;
        }
    }
}

pub fn encode_analytics_packet(
    path: &str,
    sdr_white: f32,
    histogram: Option<&HistogramData>,
    waveform: Option<&WaveformData>,
) -> Vec<u8> {
    let put_u32 = |out: &mut Vec<u8>, v: usize| out.extend_from_slice(&(v as u32).to_le_bytes());
    let wave_len = waveform.map_or(0, |w| {
        w.rgb.len() + w.luma.len() + w.parade.len() + w.vectorscope.len()
    });
    let mut out = Vec::with_capacity(path.len() + 4 * 256 * 4 + wave_len + 40);

    put_u32(&mut out, path.len());
    out.extend_from_slice(path.as_bytes());
    out.extend_from_slice(&sdr_white.to_le_bytes());

    match histogram {
        Some(h) => {
            put_u32(&mut out, h.red.len());
            for channel in [&h.red, &h.green, &h.blue, &h.luma] {
                for v in channel.iter() {
                    out.extend_from_slice(&v.to_le_bytes());
                }
            }
        }
        None => put_u32(&mut out, 0),
    }

    match waveform {
        Some(w) => {
            put_u32(&mut out, w.width as usize);
            put_u32(&mut out, w.height as usize);
            for plane in [&w.rgb, &w.luma, &w.parade, &w.vectorscope] {
                put_u32(&mut out, plane.len());
                out.extend_from_slice(plane);
            }
        }
        None => {
            put_u32(&mut out, 0);
            put_u32(&mut out, 0);
        }
    }

    out
}

pub fn calculate_waveform(
    frame: &AnalyticsFrame,
    active_channel: Option<&str>,
) -> Result<WaveformData, String> {
    let scope = ScopeFrame {
        rgba: &frame.data,
        width: frame.width,
        height: frame.height,
        row_stride: frame.row_stride,
        peak: frame.peak,
        weights: None,
    };
    analyze_waveform(&scope, active_channel).map(|analysis| analysis.planes)
}
