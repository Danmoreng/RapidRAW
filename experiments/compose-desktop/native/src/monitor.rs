use std::ffi::{c_char, c_int, c_long, c_uchar, c_ulong, c_void};
use std::ptr;

use anyhow::{Context, Result, anyhow};
use half::f16;
use moxcms::{ColorProfile, Layout, RenderingIntent, TransformOptions};

#[link(name = "X11")]
unsafe extern "C" {
    fn XDefaultRootWindow(display: *mut c_void) -> c_ulong;
    fn XInternAtom(display: *mut c_void, name: *const c_char, only_if_exists: c_int) -> c_ulong;
    fn XGetWindowProperty(
        display: *mut c_void,
        window: c_ulong,
        property: c_ulong,
        offset: c_long,
        length: c_long,
        delete: c_int,
        requested_type: c_ulong,
        actual_type: *mut c_ulong,
        format: *mut c_int,
        count: *mut c_ulong,
        bytes_after: *mut c_ulong,
        value: *mut *mut c_uchar,
    ) -> c_int;
    fn XFree(ptr: *mut c_void) -> c_int;
}

fn root_profile(display: *mut c_void) -> Option<Vec<u8>> {
    unsafe {
        let property = XInternAtom(display, c"_ICC_PROFILE".as_ptr(), 1);
        if property == 0 {
            return None;
        }
        let mut actual_type = 0;
        let mut format = 0;
        let mut count = 0;
        let mut remaining = 0;
        let mut bytes = ptr::null_mut();
        let status = XGetWindowProperty(
            display,
            XDefaultRootWindow(display),
            property,
            0,
            4 * 1024 * 1024,
            0,
            0,
            &mut actual_type,
            &mut format,
            &mut count,
            &mut remaining,
            &mut bytes,
        );
        if bytes.is_null() {
            return None;
        }
        let result =
            (status == 0 && actual_type != 0 && format == 8 && count > 0 && remaining == 0)
                .then(|| std::slice::from_raw_parts(bytes, count as usize).to_vec());
        XFree(bytes.cast());
        result
    }
}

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
    pub fn new(display: *mut c_void, device: &wgpu::Device, queue: &wgpu::Queue) -> Self {
        let profile = match std::env::var_os("RAPIDRAW_MONITOR_PROFILE") {
            Some(path) => std::fs::read(path)
                .context("Could not read the configured monitor profile")
                .map(Some),
            None => Ok(root_profile(display)),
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
            eprintln!("Display color: monitor ICC applied on X11");
        } else {
            eprintln!("Display color: sRGB (no usable X11 monitor ICC)");
        }
        Self {
            view: texture.create_view(&Default::default()),
            active: lut.is_some(),
        }
    }
}
