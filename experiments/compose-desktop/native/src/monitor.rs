use anyhow::{Context, Result, anyhow};
use half::f16;
use moxcms::{ColorProfile, Layout, RenderingIntent, TransformOptions};

use crate::platform::{NAME, PreviewWindow};

fn build_lut(profile: &[u8], size: u32) -> Result<Vec<[f16; 4]>> {
    let target = ColorProfile::new_from_slice(profile).map_err(|e| anyhow!("{e}"))?;
    let transform = ColorProfile::new_srgb()
        .create_transform_f32(
            Layout::Rgb,
            &target,
            Layout::Rgb,
            TransformOptions {
                rendering_intent: RenderingIntent::RelativeColorimetric,
                ..TransformOptions::default()
            },
        )
        .map_err(|e| anyhow!("{e}"))?;
    let mut source = Vec::with_capacity((size.pow(3) * 3) as usize);
    let max = (size - 1) as f32;
    for b in 0..size {
        for g in 0..size {
            for r in 0..size {
                source.extend([r as f32 / max, g as f32 / max, b as f32 / max]);
            }
        }
    }
    let mut encoded = vec![0.0; source.len()];
    transform
        .transform(&source, &mut encoded)
        .map_err(|e| anyhow!("{e}"))?;
    Ok(encoded
        .chunks_exact(3)
        .map(|p| {
            [
                f16::from_f32(p[0].clamp(0.0, 1.0)),
                f16::from_f32(p[1].clamp(0.0, 1.0)),
                f16::from_f32(p[2].clamp(0.0, 1.0)),
                f16::ONE,
            ]
        })
        .collect())
}

pub(crate) struct MonitorLut {
    pub view: wgpu::TextureView,
    pub active: bool,
}

impl MonitorLut {
    pub fn new(window: &PreviewWindow, device: &wgpu::Device, queue: &wgpu::Queue) -> Self {
        let profile = match std::env::var_os("RAPIDRAW_MONITOR_PROFILE") {
            Some(path) => std::fs::read(path)
                .context("Could not read the configured monitor profile")
                .map(Some),
            None => Ok(window.monitor_profile()),
        };
        let lut = match profile.and_then(|profile| profile.map(|p| build_lut(&p, 33)).transpose()) {
            Ok(lut) => lut,
            Err(error) => {
                eprintln!("Display color: using sRGB ({error})");
                None
            }
        };
        let size = if lut.is_some() { 33 } else { 1 };
        let extent = wgpu::Extent3d {
            width: size,
            height: size,
            depth_or_array_layers: size,
        };
        let texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Monitor ICC LUT"),
            size: extent,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D3,
            format: wgpu::TextureFormat::Rgba16Float,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
            texture_binding_view_dimension: None,
        });
        if let Some(lut) = lut.as_ref() {
            queue.write_texture(
                texture.as_image_copy(),
                bytemuck::cast_slice(lut),
                wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(size * 8),
                    rows_per_image: Some(size),
                },
                extent,
            );
            eprintln!("Display color: monitor ICC applied on {NAME}");
        } else {
            eprintln!("Display color: sRGB (no usable {NAME} monitor ICC)");
        }
        Self {
            view: texture.create_view(&Default::default()),
            active: lut.is_some(),
        }
    }
}
