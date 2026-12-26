use std::ffi::{c_char, c_int};
use std::io::{BufWriter, Write};
use std::path::Path;
use std::ptr;
use std::sync::{Arc, atomic::Ordering, mpsc};
use std::time::Duration;

use anyhow::{Context, Result, anyhow, ensure};
use image::metadata::Orientation;
use image::{
    DynamicImage, ExtendedColorType, ImageDecoder, ImageEncoder, ImageReader, Rgb32FImage,
};
use moxcms::{ColorProfile, Layout, RenderingIntent, TransformF32Executor, TransformOptions};
use rayon::prelude::*;
use tiff::{
    encoder::{TiffEncoder, colortype::RGB16},
    tags::Tag,
};

use little_exif::ifd::ExifTagGroup;

use crate::denoise::{Bm3dSettings, DEFAULT_BM3D_STRENGTH, DenoiseMethod};
use crate::export_metadata::{ExportMetadata, is_cr3};
use crate::healing::apply_healing;
use crate::masks::{LocalWork, parse_work};
use crate::lut::{SharedLuts, clone_luts};
use crate::raw::{DecodeRequest, RawOptions, develop_file, ffi_result, ffi_string};
use crate::recipe::Edit;
use crate::render::color_space::{OutputColorSpace, srgb_decode, srgb_encode};
use crate::render::hdr::{REFERENCE_WHITE_NITS, pq_from_nits};
use crate::renderer::{HDR_EXPORT_HEADROOM, Renderer, SourceColor, Viewing, vulkan_instance};
use crate::tiff_metadata::{write_main_ifd, write_sub_ifd};

pub(crate) struct ExportSource {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<[f32; 4]>,
    pub raw: Option<SourceColor>,
}

pub(crate) fn load_source(path: &Path, cancel: Option<(DecodeRequest, usize)>, options: RawOptions) -> Result<ExportSource> {
    if is_cr3(path) {
        let (decoded, color, _) = develop_file(path, cancel, options)?;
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
            raw: Some(color),
        });
    }

    load_raster_source(path)
}

pub(crate) fn load_raster_source(path: &Path) -> Result<ExportSource> {
    let (image, profile) = decode_raster(path)?;
    linear_raster_source(image, profile)
}

pub(crate) fn decode_raster(path: &Path) -> Result<(DynamicImage, Option<Vec<u8>>)> {
    let mut decoder = ImageReader::open(path)?
        .with_guessed_format()?
        .into_decoder()?;
    let orientation = decoder.orientation()?;
    let profile = decoder.icc_profile()?;
    let mut image = DynamicImage::from_decoder(decoder)?;
    image.apply_orientation(orientation);
    Ok((image, profile))
}

pub(crate) fn linear_raster_source(
    image: DynamicImage,
    profile: Option<Vec<u8>>,
) -> Result<ExportSource> {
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

#[derive(Clone, Copy)]
pub(crate) enum FileFormat {
    Jpeg,
    Tiff,
    Png,
    HdrPng,
    #[cfg(feature = "calibration")]
    GeometryTiff,
}

impl FileFormat {
    fn from_code(code: c_int) -> Result<Self> {
        match code {
            0 => Ok(Self::Jpeg),
            1 => Ok(Self::Tiff),
            2 => Ok(Self::Png),
            3 => Ok(Self::HdrPng),
            _ => Err(anyhow!("Unsupported export format.")),
        }
    }

    fn label(self) -> &'static str {
        match self {
            Self::Jpeg => "JPEG RGB8",
            Self::Tiff => "TIFF RGB16",
            Self::Png => "PNG RGB16",
            Self::HdrPng => "PNG RGB16 PQ",
            #[cfg(feature = "calibration")]
            Self::GeometryTiff => "TIFF RGB32F linear Rec.2020",
        }
    }
}

pub(crate) struct Options {
    pub format: FileFormat,
    pub color_space: OutputColorSpace,
    pub longest_edge: u32,
    pub jpeg_quality: u8,
    pub metadata: ExportMetadata,
    pub denoise: DenoiseMethod,
    pub prefer_gpu: Option<bool>,
    pub entry_point: &'static str,
}

pub(crate) struct ExportReport {
    #[cfg(feature = "calibration")]
    pub adapter: wgpu::AdapterInfo,
    #[cfg(feature = "calibration")]
    pub source_color: Option<SourceColor>,
    #[cfg(feature = "calibration")]
    pub dimensions: [u32; 2],
}

fn output_color_space(code: c_int) -> Result<OutputColorSpace> {
    match code {
        0 => Ok(OutputColorSpace::Srgb),
        1 => Ok(OutputColorSpace::DisplayP3),
        2 => Ok(OutputColorSpace::AdobeRgb),
        3 => Ok(OutputColorSpace::ProPhotoRgb),
        4 => Ok(OutputColorSpace::Rec2020),
        _ => Err(anyhow!("Unsupported export color space.")),
    }
}

pub(crate) fn fit_longest_edge(width: u32, height: u32, edge: u32) -> (u32, u32) {
    let max = width.max(height);
    if edge == 0 || edge >= max {
        return (width, height);
    }
    let scale = |value: u32| {
        let numerator = u64::from(value) * u64::from(edge);
        ((numerator + u64::from(max / 2)) / u64::from(max)).max(1) as u32
    };
    (scale(width), scale(height))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_raster_dimensions(source: *const c_char, output: *mut [u32; 2]) -> c_int {
    ffi_result(1, || {
        ensure!(!output.is_null(), "Missing raster dimensions output.");
        let source = Path::new(unsafe { ffi_string(source)? });
        let mut decoder = ImageReader::open(source)?.with_guessed_format()?.into_decoder()?;
        let (width, height) = decoder.dimensions();
        let turns_sideways = matches!(decoder.orientation()?, Orientation::Rotate90 | Orientation::Rotate270
            | Orientation::Rotate90FlipH | Orientation::Rotate270FlipH);
        unsafe { *output = if turns_sideways { [height, width] } else { [width, height] } };
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_output_dimensions(
    edit: *const f32,
    edit_length: usize,
    width: u32,
    height: u32,
    edge: u32,
    output: *mut [u32; 2],
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !output.is_null() && width > 0 && height > 0 && !edit.is_null() && Edit::accepts_length(edit_length),
            "Invalid source dimensions or edit."
        );
        let edit = unsafe { Edit::read_wire(edit, edit_length)? };
        let (width, height) = edit.output_size(width, height);
        let (width, height) = fit_longest_edge(width, height, edge);
        unsafe { *output = [width, height] };
        Ok(0)
    })
}

pub(crate) fn export(
    source: &Path,
    destination: &Path,
    edit: Edit,
    options: Options,
    work: LocalWork,
    cancel: Option<(DecodeRequest, usize)>,
    luts: Option<SharedLuts>,
) -> Result<ExportReport> {
    let check_cancel = || -> Result<()> {
        ensure!(
            !cancel.as_ref().is_some_and(|(request, generation)| {
                request.load(Ordering::Acquire) != *generation
            }),
            "Export cancelled."
        );
        Ok(())
    };
    check_cancel()?;
    ensure!(!destination.exists(), "The output file already exists.");
    let _ready_lut = edit.lut.prepare(luts.as_ref())?;
    let source_path = source;
    let mut source =
        load_source(source_path, cancel.clone(), edit.raw_options()).context("Could not load the export source.")?;
    let (width, height) = edit.output_size(source.width, source.height);
    let denoise = if edit.bm3d.is_off() {
        Bm3dSettings { method: options.denoise, strength: DEFAULT_BM3D_STRENGTH }
    } else {
        edit.bm3d
    };
    let prefer_gpu = options.prefer_gpu.unwrap_or(matches!(denoise.method, DenoiseMethod::Bm3dVulkan | DenoiseMethod::Nind));
    // Optional denoising uses its own device. Export rendering starts after the filter completes.
    denoise.apply(&mut source, prefer_gpu, check_cancel, |_| {}, || {})?;
    let instance = vulkan_instance();
    let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
        power_preference: wgpu::PowerPreference::HighPerformance,
        ..Default::default()
    }))?;
    #[cfg(feature = "calibration")]
    let source_color = source.raw;
    ensure!(
        adapter
            .features()
            .contains(wgpu::Features::FLOAT32_FILTERABLE),
        "The adapter cannot filter full-precision export images."
    );
    let source_mode = if source.raw.is_some() { 3 } else { 2 };
    #[cfg(feature = "calibration")]
    let source_mode = if matches!(options.format, FileFormat::GeometryTiff) {
        5 // Read the geometry sample before development controls and output conversion.
    } else {
        source_mode
    };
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
    apply_healing(
        &mut source.rgba,
        source.width,
        source.height,
        &work.healing,
        check_cancel,
    )
    .context("Could not apply the healing strokes.")?;
    let hdr = matches!(options.format, FileFormat::HdrPng);
    let entry_point = if hdr { "hdr_export_main" } else { options.entry_point };
    let renderer = Renderer::new(&device, wgpu::TextureFormat::Rgba32Float, entry_point, luts);
    let mut picture = renderer.picture(
        &device,
        source.width,
        source.height,
        wgpu::TextureFormat::Rgba32Float,
        source.raw,
        None,
    )?;
    picture.upload(&queue, bytemuck::cast_slice(&source.rgba));
    drop(source);
    renderer.set_local_masks(&queue, &picture, work.masks, None)?;
    renderer.update(
        &queue,
        [width, height],
        &picture,
        edit,
        Viewing::default(),
        source_mode,
    );
    check_cancel()?;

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
        texture_binding_view_dimension: None,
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
    let submit = queue.submit([commands.finish()]).context("Failed to submit export commands.")?;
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
    check_cancel()?;
    let mapped = readback.slice(..).get_mapped_range()?;
    let (output_width, output_height) = fit_longest_edge(width, height, options.longest_edge);
    // Scale into the resampler's normalized f32 range and restore the HDR
    // headroom before applying the absolute PQ curve.
    let peak = if hdr { HDR_EXPORT_HEADROOM } else { 1.0 };
    let resized = if (output_width, output_height) != (width, height) {
        let linear = mapped
            .par_chunks_exact(padded as usize)
            .flat_map_iter(|row| {
                bytemuck::cast_slice::<u8, [f32; 4]>(&row[..width as usize * 16])
                    .iter()
                    .flat_map(|pixel| pixel[..3].iter().map(|value| value.clamp(0.0, peak) / peak))
            })
            .collect();
        let full = Rgb32FImage::from_raw(width, height, linear).context("Invalid export image.")?;
        Some(image::imageops::resize(
            &full,
            output_width,
            output_height,
            image::imageops::FilterType::Lanczos3,
        ))
    } else {
        None
    };
    check_cancel()?;
    let color_space = if hdr { OutputColorSpace::Rec2020 } else { options.color_space };
    let metadata = options.metadata.collect(source_path, [output_width, output_height], color_space);
    check_cancel()?;
    let icc = color_space.icc_profile();
    let transform = if hdr { None } else { export_color_transform(color_space)? };
    let encode_16 = |value: f32| (value * 65535.0).round() as u16;
    let parent = destination
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    match options.format {
        #[cfg(feature = "calibration")]
        FileFormat::GeometryTiff => {
            ensure!(!hdr && resized.is_none(), "Geometry diagnostics require full-size SDR geometry.");
            let pixels = mapped
                .par_chunks_exact(padded as usize)
                .flat_map_iter(|row| {
                    bytemuck::cast_slice::<u8, [f32; 4]>(&row[..width as usize * 16])
                        .iter()
                        .flat_map(|pixel| pixel[..3].iter().copied())
                })
                .collect::<Vec<_>>();
            let mut encoder = TiffEncoder::new(file.as_file_mut())?;
            encoder.write_image::<tiff::encoder::colortype::RGB32Float>(width, height, &pixels)?;
        }
        FileFormat::Tiff => {
            let pixels = encode_output(resized.as_ref(), &mapped, padded, width, transform.as_deref(), encode_16)?;
            let mut encoder = TiffEncoder::new(file.as_file_mut())?;
            let exif = write_sub_ifd(&mut encoder, metadata.as_ref(), ExifTagGroup::EXIF)
                .map_err(|message| anyhow!("{message}"))?;
            let gps = write_sub_ifd(&mut encoder, metadata.as_ref(), ExifTagGroup::GPS)
                .map_err(|message| anyhow!("{message}"))?;
            let mut output = encoder.new_image::<RGB16>(output_width, output_height)?;
            if let Some(meta) = metadata.as_ref() {
                write_main_ifd(output.encoder(), Some(meta), None, exif, gps, Some(icc))
                    .map_err(|message| anyhow!("{message}"))?;
            } else {
                output.encoder().write_tag(Tag::IccProfile, icc)?;
            }
            output.write_data(&pixels)?;
        }
        FileFormat::Jpeg => {
            let pixels = encode_output(
                resized.as_ref(), &mapped, padded, width, transform.as_deref(),
                |value| (value * 255.0).round() as u8,
            )?;
            let mut writer = BufWriter::new(file.as_file_mut());
            let mut encoder = image::codecs::jpeg::JpegEncoder::new_with_quality(
                &mut writer,
                options.jpeg_quality,
            );
            encoder.set_icc_profile(icc.to_vec())?;
            if let Some(metadata) = metadata {
                encoder.set_exif_metadata(metadata.encode()?)?;
            }
            encoder.encode(
                &pixels,
                output_width,
                output_height,
                ExtendedColorType::Rgb8,
            )?;
            writer.flush()?;
        }
        FileFormat::Png => {
            let pixels = encode_output(resized.as_ref(), &mapped, padded, width, transform.as_deref(), encode_16)?;
            let mut writer = BufWriter::new(file.as_file_mut());
            let mut encoder = image::codecs::png::PngEncoder::new(&mut writer);
            encoder.set_icc_profile(icc.to_vec())?;
            if let Some(metadata) = metadata {
                encoder.set_exif_metadata(metadata.encode()?)?;
            }
            encoder.write_image(
                bytemuck::cast_slice(&pixels),
                output_width,
                output_height,
                ExtendedColorType::Rgb16,
            )?;
            writer.flush()?;
        }
        FileFormat::HdrPng => {
            let pq = |value: f32| {
                encode_16(pq_from_nits(value.clamp(0.0, peak) * REFERENCE_WHITE_NITS)).to_be_bytes()
            };
            let bytes = match resized.as_ref() {
                Some(image) => image.as_raw().par_iter().map(|value| pq(value * peak)).collect::<Vec<_>>(),
                None => mapped.par_chunks_exact(padded as usize).flat_map_iter(|row| {
                    bytemuck::cast_slice::<u8, [f32; 4]>(&row[..width as usize * 16]).iter()
                        .flat_map(|pixel| pixel[..3].iter().map(|value| pq(*value)))
                }).collect(),
            };
            check_cancel()?;
            let mut info = png::Info::with_size(output_width, output_height);
            info.color_type = png::ColorType::Rgb;
            info.bit_depth = png::BitDepth::Sixteen;
            info.exif_metadata = metadata.map(|value| value.encode().map(Into::into)).transpose()?;
            let mut writer = BufWriter::new(file.as_file_mut());
            let mut output = png::Encoder::with_info(&mut writer, info)?.write_header()?;
            // png 0.18 reads cICP into Info, but does not serialize it from Info.
            // BT.2100 PQ, Rec. 2020 primaries, RGB, full range.
            output.write_chunk(png::chunk::cICP, &[9, 16, 0, 1])?;
            output.write_image_data(bytemuck::cast_slice(&bytes))?;
            output.finish()?;
            writer.flush()?;
        }
    }
    drop(mapped);
    readback.unmap();
    file.as_file().sync_all()?;
    check_cancel()?;
    file.persist_noclobber(destination)
        .context("Could not save export without overwriting an existing file.")?;
    if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
        let color_name = match color_space {
            OutputColorSpace::Srgb => "sRGB",
            OutputColorSpace::DisplayP3 => "Display P3",
            OutputColorSpace::AdobeRgb => "Adobe RGB",
            OutputColorSpace::ProPhotoRgb => "ProPhoto RGB",
            OutputColorSpace::Rec2020 => "Rec. 2020",
        };
        eprintln!(
            "Exported {output_width}x{output_height} tagged {color_name} {}",
            options.format.label()
        );
    }
    Ok(ExportReport {
        #[cfg(feature = "calibration")]
        adapter: adapter.get_info(),
        #[cfg(feature = "calibration")]
        source_color,
        #[cfg(feature = "calibration")]
        dimensions: [output_width, output_height],
    })
}

fn export_color_transform(space: OutputColorSpace) -> Result<Option<Arc<TransformF32Executor>>> {
    if space == OutputColorSpace::Srgb {
        return Ok(None);
    }
    // Both profiles describe the SDR appearance. Use the very same payloads that are embedded
    // in exports so that viewers interpret the conversion consistently, including near black.
    let source = ColorProfile::new_from_slice(OutputColorSpace::Srgb.icc_profile())
        .map_err(|error| anyhow!("Could not read the sRGB export profile: {error}"))?;
    let target = ColorProfile::new_from_slice(space.icc_profile())
        .map_err(|error| anyhow!("Could not read the destination export profile: {error}"))?;
    let transform = source.create_transform_f32(
        Layout::Rgb,
        &target,
        Layout::Rgb,
        TransformOptions {
            rendering_intent: RenderingIntent::RelativeColorimetric,
            ..TransformOptions::default()
        },
    );
    Ok(Some(transform.map_err(|error| anyhow!("Could not convert export colors: {error}"))?))
}

fn encode_output<T: Copy + Default + Send>(
    resized: Option<&Rgb32FImage>,
    mapped: &[u8],
    padded: u32,
    width: u32,
    transform: Option<&TransformF32Executor>,
    quantize: impl Fn(f32) -> T + Sync,
) -> Result<Vec<T>> {
    let row_samples = resized.map_or(width, Rgb32FImage::width) as usize * 3;
    let height = resized.map_or(mapped.len() / padded as usize, |image| image.height() as usize);
    let mut output = vec![T::default(); row_samples * height];
    output.par_chunks_mut(row_samples).enumerate().try_for_each_init(
        || (Vec::new(), Vec::new()),
        |(source, converted), (row, output)| {
            let encode = |value: f32| srgb_encode(value.clamp(0.0, 1.0));
            let mut write = |values: &mut dyn Iterator<Item = f32>| {
                if let Some(transform) = transform {
                    source.clear();
                    source.extend(values.map(encode));
                    converted.resize(source.len(), 0.0);
                    transform.transform(source, converted)
                        .map_err(|error| anyhow!("Could not convert export colors: {error}"))?;
                    for (sample, value) in output.iter_mut().zip(converted.iter().copied()) {
                        *sample = quantize(value.clamp(0.0, 1.0));
                    }
                } else {
                    for (sample, value) in output.iter_mut().zip(values) {
                        *sample = quantize(encode(value));
                    }
                }
                Ok::<(), anyhow::Error>(())
            };
            if let Some(photo) = resized {
                write(&mut photo.as_raw()[row * row_samples..][..row_samples].iter().copied())
            } else {
                let pixels = &mapped[row * padded as usize..][..width as usize * 16];
                write(&mut bytemuck::cast_slice::<_, [f32; 4]>(pixels).iter().flat_map(|p| p[..3].iter().copied()))
            }
        },
    )?;
    Ok(output)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_v2(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    format: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length),
            "Invalid export parameters."
        );
        let source = Path::new(unsafe { ffi_string(source)? });
        let destination = Path::new(unsafe { ffi_string(destination)? });
        export(
            source,
            destination,
            unsafe { Edit::read_wire(edit, edit_length) }?,
            Options {
                format: FileFormat::from_code(format)?,
                color_space: OutputColorSpace::Srgb,
                longest_edge: 0,
                jpeg_quality: 94,
                metadata: ExportMetadata::None,
                denoise: DenoiseMethod::Off,
                prefer_gpu: None,
                entry_point: "export_main",
            },
            LocalWork::default(),
            None,
            None,
        )?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_configured(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: *const [c_int; 3],
    request: *const DecodeRequest,
) -> c_int {
    let settings =
        unsafe { settings.as_ref() }.map(|&[format, edge, quality]| [format, edge, quality, 0, 0, -1, 0]);
    configured_export(
        source,
        destination,
        edit,
        edit_length,
        settings,
        std::ptr::null(),
        request,
        None,
    )
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_configured_v2(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: *const [c_int; 4],
    request: *const DecodeRequest,
) -> c_int {
    configured_export(
        source,
        destination,
        edit,
        edit_length,
        unsafe { settings.as_ref() }.map(|&[format, edge, quality, metadata]| [format, edge, quality, metadata, 0, -1, 0]),
        std::ptr::null(),
        request,
        None,
    )
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_configured_v3(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: *const [c_int; 4],
    healing: *const c_char,
    request: *const DecodeRequest,
) -> c_int {
    unsafe { export_photo_configured_v4(source, destination, edit, edit_length, settings, healing, request, ptr::null()) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_configured_v4(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: *const [c_int; 4],
    healing: *const c_char,
    request: *const DecodeRequest,
    luts: *const SharedLuts,
) -> c_int {
    configured_export(
        source,
        destination,
        edit,
        edit_length,
        unsafe { settings.as_ref() }.map(|&[format, edge, quality, metadata]| [format, edge, quality, metadata, 0, -1, 0]),
        healing,
        request,
        unsafe { clone_luts(luts) },
    )
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_configured_v5(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: *const [c_int; 5],
    healing: *const c_char,
    request: *const DecodeRequest,
    luts: *const SharedLuts,
) -> c_int {
    configured_export(
        source, destination, edit, edit_length,
        unsafe { settings.as_ref() }.map(|&[format, edge, quality, metadata, denoise]| [format, edge, quality, metadata, denoise, -1, 0]),
        healing, request, unsafe { clone_luts(luts) },
    )
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_configured_v6(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: *const [c_int; 6],
    healing: *const c_char,
    request: *const DecodeRequest,
    luts: *const SharedLuts,
) -> c_int {
    let settings = unsafe { settings.as_ref() }
        .map(|&[format, edge, quality, metadata, denoise, gpu]| [format, edge, quality, metadata, denoise, gpu, 0]);
    configured_export(source, destination, edit, edit_length, settings, healing, request, unsafe { clone_luts(luts) })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn export_photo_configured_v7(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: *const [c_int; 7],
    healing: *const c_char,
    request: *const DecodeRequest,
    luts: *const SharedLuts,
) -> c_int {
    configured_export(
        source, destination, edit, edit_length,
        unsafe { settings.as_ref().copied() }, healing, request, unsafe { clone_luts(luts) },
    )
}

fn configured_export(
    source: *const c_char,
    destination: *const c_char,
    edit: *const f32,
    edit_length: usize,
    settings: Option<[c_int; 7]>,
    healing: *const c_char,
    request: *const DecodeRequest,
    luts: Option<SharedLuts>,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !edit.is_null() && Edit::accepts_length(edit_length),
            "Invalid export parameters."
        );
        let [format, longest_edge, jpeg_quality, metadata, denoise, gpu, color_space] =
            settings.context("Invalid export options.")?;
        ensure!(
            longest_edge >= 0 && (1..=100).contains(&jpeg_quality),
            "Invalid export options."
        );
        let cancel = (!request.is_null()).then(|| (unsafe { Arc::clone(&*request) }, 0));
        let work = if healing.is_null() {
            LocalWork::default()
        } else {
            parse_work(unsafe { ffi_string(healing)? })?
        };
        export(
            Path::new(unsafe { ffi_string(source)? }),
            Path::new(unsafe { ffi_string(destination)? }),
            unsafe { Edit::read_wire(edit, edit_length) }?,
            Options {
                format: FileFormat::from_code(format)?,
                color_space: output_color_space(color_space)?,
                longest_edge: longest_edge as u32,
                jpeg_quality: jpeg_quality as u8,
                metadata: ExportMetadata::from_code(metadata)?,
                denoise: DenoiseMethod::from_code(denoise)?,
                prefer_gpu: match gpu {
                    -1 => None, // Legacy callers select a method through the recipe or export options.
                    0 => Some(false),
                    1 => Some(true),
                    _ => anyhow::bail!("Invalid processing preference."),
                },
                entry_point: "export_main",
            },
            work,
            cancel,
            luts,
        )?;
        Ok(0)
    })
}
