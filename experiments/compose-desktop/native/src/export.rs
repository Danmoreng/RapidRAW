use std::ffi::{c_char, c_int};
use std::path::Path;
use std::sync::mpsc;
use std::time::Duration;

use anyhow::{Context, Result, anyhow, ensure};
use image::{DynamicImage, ExtendedColorType, ImageDecoder, ImageEncoder, ImageReader};
use moxcms::{ColorProfile, Layout, TransformOptions};
use rayon::prelude::*;
use tiff::{
    encoder::{TiffEncoder, colortype::RGB16},
    tags::Tag,
};

use crate::raw::{develop_file, ffi_result, ffi_string};
use crate::recipe::Edit;
use crate::render::color_space::{OutputColorSpace, srgb_decode, srgb_encode};
use crate::renderer::{Renderer, SourceColor, Viewing, vulkan_instance};

struct ExportSource {
    width: u32,
    height: u32,
    rgba: Vec<[f32; 4]>,
    raw: Option<SourceColor>,
}

fn load_source(path: &Path) -> Result<ExportSource> {
    if path
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("cr3"))
    {
        let (decoded, white_balance, baseline) = develop_file(path, None)?;
        let (width, height) = decoded.dimensions();
        let rgba = decoded
            .as_raw()
            .par_chunks_exact(3)
            .map(|p| [p[0], p[1], p[2], 1.0])
            .collect();
        return Ok(ExportSource {
            width,
            height,
            rgba,
            raw: Some(SourceColor {
                white_balance,
                baseline,
            }),
        });
    }

    let mut decoder = ImageReader::open(path)?
        .with_guessed_format()?
        .into_decoder()?;
    let orientation = decoder.orientation()?;
    let profile = decoder.icc_profile()?;
    let mut image = DynamicImage::from_decoder(decoder)?;
    image.apply_orientation(orientation);
    let rgb = image.into_rgba32f();
    let (width, height) = rgb.dimensions();
    let raw = rgb.into_raw();
    let mut pixels = raw
        .chunks_exact(4)
        .map(|p| [p[0], p[1], p[2], p[3]])
        .collect::<Vec<_>>();
    if let Some(bytes) = profile {
        let profile = ColorProfile::new_from_slice(&bytes).map_err(|e| anyhow!("{e}"))?;
        let transform = profile
            .create_transform_f32(
                Layout::Rgb,
                &ColorProfile::new_srgb(),
                Layout::Rgb,
                TransformOptions::default(),
            )
            .map_err(|e| anyhow!("{e}"))?;
        let source = pixels
            .iter()
            .flat_map(|p| p[..3].iter().copied())
            .collect::<Vec<_>>();
        let mut encoded = vec![0.0; source.len()];
        transform
            .transform(&source, &mut encoded)
            .map_err(|e| anyhow!("{e}"))?;
        for (p, rgb) in pixels.iter_mut().zip(encoded.chunks_exact(3)) {
            p[..3].copy_from_slice(rgb);
        }
    }
    pixels
        .par_iter_mut()
        .for_each(|p| p[..3].iter_mut().for_each(|v| *v = srgb_decode(*v)));
    Ok(ExportSource {
        width,
        height,
        rgba: pixels,
        raw: None,
    })
}

fn export(source: &Path, destination: &Path, edit: Edit, tiff: bool) -> Result<()> {
    ensure!(!destination.exists(), "The output file already exists.");
    let source = load_source(source).context("Could not load the export source.")?;
    let [left, top, right, bottom] = edit.crop;
    let cropped_width = (source.width as f32 * (right - left)).round().max(1.0) as u32;
    let cropped_height = (source.height as f32 * (bottom - top)).round().max(1.0) as u32;
    let (width, height) = if edit.quarter_turns % 2 == 1 {
        (cropped_height, cropped_width)
    } else {
        (cropped_width, cropped_height)
    };
    let instance = vulkan_instance();
    let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
        power_preference: wgpu::PowerPreference::HighPerformance,
        ..Default::default()
    }))?;
    ensure!(
        adapter
            .features()
            .contains(wgpu::Features::FLOAT32_FILTERABLE),
        "The adapter cannot filter full-precision export images."
    );
    let source_mode = if source.raw.is_some() { 3 } else { 2 };
    let padded = (width * 16).next_multiple_of(wgpu::COPY_BYTES_PER_ROW_ALIGNMENT);
    let byte_len = u64::from(padded) * u64::from(height);
    let limits = adapter.limits();
    ensure!(
        byte_len <= limits.max_buffer_size,
        "The export exceeds the GPU buffer limits."
    );
    let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
        required_features: wgpu::Features::FLOAT32_FILTERABLE,
        required_limits: wgpu::Limits {
            max_buffer_size: limits.max_buffer_size,
            ..wgpu::Limits::default().using_resolution(limits)
        },
        ..Default::default()
    }))?;
    let renderer = Renderer::new(&device, wgpu::TextureFormat::Rgba32Float, "export_main");
    let picture = renderer.picture(
        &device,
        source.width,
        source.height,
        wgpu::TextureFormat::Rgba32Float,
        source.raw,
        None,
    )?;
    picture.upload(&queue, bytemuck::cast_slice(&source.rgba));
    drop(source);
    renderer.update(
        &queue,
        [width, height],
        &picture,
        edit,
        Viewing::default(),
        source_mode,
    );

    let extent = wgpu::Extent3d {
        width,
        height,
        depth_or_array_layers: 1,
    };
    let target = device.create_texture(&wgpu::TextureDescriptor {
        label: Some("Full precision export target"),
        size: extent,
        mip_level_count: 1,
        sample_count: 1,
        dimension: wgpu::TextureDimension::D2,
        format: wgpu::TextureFormat::Rgba32Float,
        usage: wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_SRC,
        view_formats: &[],
    });
    let readback = device.create_buffer(&wgpu::BufferDescriptor {
        label: Some("Export readback"),
        size: byte_len,
        usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
        mapped_at_creation: false,
    });
    let mut commands = device.create_command_encoder(&Default::default());
    renderer.render(
        &mut commands,
        &target.create_view(&Default::default()),
        &picture,
        None,
    );
    commands.copy_texture_to_buffer(
        target.as_image_copy(),
        wgpu::TexelCopyBufferInfo {
            buffer: &readback,
            layout: wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(padded),
                rows_per_image: Some(height),
            },
        },
        extent,
    );
    let submit = queue.submit([commands.finish()]);
    let (send, receive) = mpsc::channel();
    readback
        .slice(..)
        .map_async(wgpu::MapMode::Read, move |result| {
            let _ = send.send(result);
        });
    device.poll(wgpu::PollType::Wait {
        submission_index: Some(submit),
        timeout: Some(Duration::from_secs(90)),
    })?;
    receive
        .recv_timeout(Duration::from_secs(5))
        .context("The export buffer did not become readable.")??;
    let mapped = readback.slice(..).get_mapped_range();
    let icc = OutputColorSpace::Srgb.icc_profile();
    let parent = destination
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    if tiff {
        let pixels = encode_pixels(&mapped, padded, width, |linear| {
            (srgb_encode(linear) * 65535.0).round() as u16
        });
        let mut encoder = TiffEncoder::new(file.as_file_mut())?;
        let mut output = encoder.new_image::<RGB16>(width, height)?;
        output.encoder().write_tag(Tag::IccProfile, icc)?;
        output.write_data(&pixels)?;
    } else {
        let pixels = encode_pixels(&mapped, padded, width, |linear| {
            (srgb_encode(linear) * 255.0).round() as u8
        });
        let mut encoder =
            image::codecs::jpeg::JpegEncoder::new_with_quality(file.as_file_mut(), 94);
        encoder.set_icc_profile(icc.to_vec())?;
        encoder.encode(&pixels, width, height, ExtendedColorType::Rgb8)?;
    }
    drop(mapped);
    readback.unmap();
    file.as_file().sync_all()?;
    file.persist_noclobber(destination)
        .context("Could not save export without overwriting an existing file.")?;
    if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
        eprintln!(
            "Exported {width}x{height} tagged sRGB {}",
            if tiff { "TIFF RGB16" } else { "JPEG RGB8" }
        );
    }
    Ok(())
}

fn encode_pixels<T: Send>(
    bytes: &[u8],
    padded: u32,
    width: u32,
    encode: impl Fn(f32) -> T + Sync,
) -> Vec<T> {
    bytes
        .par_chunks_exact(padded as usize)
        .flat_map_iter(|row| {
            bytemuck::cast_slice::<u8, [f32; 4]>(&row[..width as usize * 16])
                .iter()
                .flat_map(|pixel| {
                    pixel[..3]
                        .iter()
                        .map(|linear| encode(linear.clamp(0.0, 1.0)))
                })
        })
        .collect()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo(
    source: *const c_char,
    destination: *const c_char,
    edit: *const [f32; Edit::LENGTH],
    format: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && (0..=1).contains(&format),
            "Invalid export parameters."
        );
        let source = Path::new(unsafe { ffi_string(source)? });
        let destination = Path::new(unsafe { ffi_string(destination)? });
        export(
            source,
            destination,
            Edit::from_values(unsafe { *edit })?,
            format == 1,
        )?;
        Ok(0)
    })
}
