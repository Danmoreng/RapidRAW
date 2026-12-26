use std::{
    ffi::{c_char, c_int},
    panic::{AssertUnwindSafe, catch_unwind},
    path::Path,
    ptr,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU32, Ordering},
        mpsc,
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use half::f16;
use image::Rgb32FImage;
use rayon::prelude::*;
use serde::{Deserialize, Serialize};

use crate::export::{ExportSource, load_source};
use crate::raw::{DecodeRequest, RawOptions, ffi_result, ffi_string};
use crate::renderer::{SourceColor, vulkan_instance};

#[allow(dead_code)]
#[path = "../../../../src-tauri/src/ai/bm3d.rs"]
mod bm3d;
#[path = "../../../../src-tauri/src/ai/denoise_post.rs"]
pub(crate) mod post;
#[path = "../../../../src-tauri/src/ai/denoise_grid.rs"]
mod grid;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/ai/tiling.rs"]
mod tiling;
mod nind;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum DenoiseMethod {
    #[default]
    Off,
    Bm3dCpu,
    Bm3dVulkan,
    Nind,
}

impl DenoiseMethod {
    pub fn from_code(code: i32) -> Result<Self> {
        Ok(match code {
            0 => Self::Off,
            1 => Self::Bm3dCpu,
            2 => Self::Bm3dVulkan,
            3 => Self::Nind,
            _ => anyhow::bail!("Invalid denoising method."),
        })
    }

    pub fn code(self) -> f32 {
        match self {
            Self::Off => 0.0,
            Self::Bm3dCpu => 1.0,
            Self::Bm3dVulkan => 2.0,
            Self::Nind => 3.0,
        }
    }
}

pub(crate) const DEFAULT_BM3D_STRENGTH: f32 = 15.0;

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Bm3dSettings {
    pub method: DenoiseMethod,
    pub strength: f32,
}

impl Bm3dSettings {
    pub fn from_values(method: f32, strength: f32) -> Result<Self> {
        ensure!(
            method.fract() == 0.0 && strength.is_finite(),
            "Invalid denoising settings."
        );
        let method = DenoiseMethod::from_code(method as i32)?;
        Ok(if method == DenoiseMethod::Off {
            Self::default()
        } else {
            Self {
                method,
                strength: strength.clamp(1.0, 100.0),
            }
        })
    }

    pub fn is_off(&self) -> bool {
        self.method == DenoiseMethod::Off
    }

    pub fn apply(
        self,
        source: &mut ExportSource,
        prefer_gpu: bool,
        check_cancel: impl Fn() -> Result<()> + Sync,
        progress: impl Fn(f32) + Sync,
        on_fallback: impl Fn(),
    ) -> Result<()> {
        if self.is_off() {
            return Ok(());
        }
        check_cancel()?;
        let started = Instant::now();
        let rgb = source
            .rgba
            .par_iter()
            .flat_map_iter(|p| p[..3].iter().copied())
            .collect();
        let mut original = Rgb32FImage::from_raw(source.width, source.height, rgb)
            .context("Invalid denoising source dimensions.")?;
        let intensity = self.strength / 100.0;
        let (mut filtered, backend) = if self.method == DenoiseMethod::Nind {
            let filtered = nind::filter(&original, prefer_gpu, &check_cancel, &progress, &on_fallback)?;
            (filtered, "NIND")
        } else {
            filter_bm3d(&original, intensity, prefer_gpu, &check_cancel, &progress, &on_fallback)?
        };
        check_cancel()?;
        progress(0.93);
        post::restore_source(&mut filtered, &original);
        let cached: Vec<f16> = filtered
            .as_raw()
            .par_iter()
            .map(|&v| f16::from_f32(v))
            .collect();
        drop(filtered);
        let amount = if self.method == DenoiseMethod::Nind { intensity } else { 1.0 };
        post::blend_into(&mut original, &cached, (amount, 0.15));
        check_cancel()?;
        source
            .rgba
            .par_iter_mut()
            .zip(original.as_raw().par_chunks_exact(3))
            .for_each(|(pixel, rgb)| pixel[..3].copy_from_slice(rgb));
        if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
            eprintln!("{backend} with transfers and detail recovery: {:.3}s", started.elapsed().as_secs_f64());
        }
        Ok(())
    }
}

fn filter_bm3d(
    original: &Rgb32FImage,
    intensity: f32,
    prefer_gpu: bool,
    check_cancel: &(impl Fn() -> Result<()> + Sync),
    progress: &(impl Fn(f32) + Sync),
    on_fallback: &impl Fn(),
) -> Result<(Rgb32FImage, &'static str)> {
    if prefer_gpu && original.width().min(original.height()) > bm3d::BLOCK_SIZE as u32 {
        let gpu_result = catch_unwind(AssertUnwindSafe(|| {
            filter_vulkan(original, intensity, check_cancel, progress)
        }))
        .unwrap_or_else(|_| Err(anyhow::anyhow!("Vulkan BM3D stopped unexpectedly.")));
        match gpu_result {
            Ok(filtered) => return Ok((filtered, "BM3D Vulkan")),
            Err(error) => {
                check_cancel()?;
                eprintln!("BM3D GPU fallback to CPU: {error:#}");
                on_fallback();
            }
        }
    }
    let filtered = filter(original, intensity, None, check_cancel, progress)?;
    Ok((filtered, "BM3D CPU"))
}

fn filter(
    original: &Rgb32FImage,
    intensity: f32,
    matcher: Option<&VulkanMatcher<'_>>,
    check_cancel: &(impl Fn() -> Result<()> + Sync),
    progress: &(impl Fn(f32) + Sync),
) -> Result<Rgb32FImage> {
    let mut pass = 0;
    progress(0.06);
    bm3d::denoise_with_matcher(
        original,
        intensity,
        &|fraction| {
            progress(if matcher.is_none() {
                0.06 + 0.86 * fraction
            } else if fraction < 0.5 {
                0.20 + 0.56 * fraction
            } else {
                0.64 + 0.56 * (fraction - 0.5)
            });
            Ok(())
        },
        |guide, _, _, threshold| {
            matcher
                .as_ref()
                .map(|gpu| {
                    let (start, end) = if pass == 0 {
                        (0.06, 0.20)
                    } else {
                        (0.48, 0.64)
                    };
                    pass += 1;
                    gpu.find_groups(guide, threshold, check_cancel, |fraction| {
                        progress(start + (end - start) * fraction);
                    })
                })
                .transpose()
        },
        check_cancel,
    )
}

fn filter_vulkan(
    original: &Rgb32FImage,
    intensity: f32,
    check_cancel: &(impl Fn() -> Result<()> + Sync),
    progress: &(impl Fn(f32) + Sync),
) -> Result<Rgb32FImage> {
    check_cancel()?;
    let instance = vulkan_instance();
    let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
        power_preference: wgpu::PowerPreference::HighPerformance,
        ..Default::default()
    }))?;
    let info = adapter.get_info();
    ensure!(
        info.device_type != wgpu::DeviceType::Cpu,
        "No hardware Vulkan adapter is available for BM3D."
    );
    if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
        eprintln!("BM3D adapter: {} ({:?})", info.name, info.backend);
    }
    let limits = adapter.limits();
    let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
        required_limits: wgpu::Limits {
            max_buffer_size: limits.max_buffer_size,
            ..wgpu::Limits::default().using_resolution(limits)
        },
        ..Default::default()
    }))?;
    let failure = Arc::new(Mutex::new(None::<String>));
    let uncaptured = failure.clone();
    device.on_uncaptured_error(Arc::new(move |error: wgpu::Error| {
        *uncaptured.lock().unwrap() = Some(error.to_string());
    }));
    let lost = failure.clone();
    device.set_device_lost_callback(move |_, message| {
        *lost.lock().unwrap() = Some(message);
    });
    let check_gpu = || -> Result<()> {
        check_cancel()?;
        if let Some(message) = failure.lock().unwrap().as_ref() {
            anyhow::bail!("Vulkan BM3D failed: {message}");
        }
        Ok(())
    };
    let matcher = VulkanMatcher::new(&device, &queue, original.width(), original.height())?;
    let result = filter(original, intensity, Some(&matcher), &check_gpu, progress)?;
    check_gpu()?;
    Ok(result)
}

#[derive(Default)]
pub(crate) struct DenoiseRequest {
    cancel: DecodeRequest,
    progress: AtomicU32,
    cpu_fallback: AtomicBool,
}

impl DenoiseRequest {
    fn check(&self) -> Result<()> {
        ensure!(self.cancel.load(Ordering::Acquire) == 0, "Denoising cancelled.");
        Ok(())
    }
}

pub(crate) struct DenoisedFrame {
    pub photo_source: bool,
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<[f16; 4]>,
    pub color: Option<SourceColor>,
}

#[unsafe(no_mangle)]
extern "C" fn bm3d_request_create() -> *mut DenoiseRequest {
    Box::into_raw(Box::new(DenoiseRequest::default()))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_request_cancel(request: &DenoiseRequest) {
    request.cancel.store(1, Ordering::Release);
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_request_progress(request: &DenoiseRequest) -> c_int {
    request.progress.load(Ordering::Relaxed) as c_int
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_request_cpu_fallback(request: &DenoiseRequest) -> c_int {
    i32::from(request.cpu_fallback.load(Ordering::Acquire))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_request_destroy(request: *mut DenoiseRequest) {
    drop(unsafe { Box::from_raw(request) });
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_preview(
    path: *const c_char,
    method: c_int,
    strength: f32,
    preview_limit: u32,
    request: &DenoiseRequest,
) -> *mut DenoisedFrame {
    unsafe { denoise_preview(path, method, strength, preview_limit, method == 2, request, false) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn denoise_preview_v2(
    path: *const c_char, method: c_int, strength: f32, preview_limit: u32,
    prefer_gpu: c_int, request: &DenoiseRequest,
) -> *mut DenoisedFrame {
    unsafe { denoise_preview_v3(path, method, strength, preview_limit, prefer_gpu, request, 0) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn denoise_preview_v3(
    path: *const c_char, method: c_int, strength: f32, preview_limit: u32,
    prefer_gpu: c_int, request: &DenoiseRequest, lens_ca: c_int,
) -> *mut DenoisedFrame {
    unsafe { denoise_preview(path, method, strength, preview_limit, prefer_gpu != 0, request, lens_ca != 0) }
}

unsafe fn denoise_preview(
    path: *const c_char, method: c_int, strength: f32, preview_limit: u32,
    prefer_gpu: bool, request: &DenoiseRequest, lens_ca: bool,
) -> *mut DenoisedFrame {
    ffi_result(ptr::null_mut(), || {
        let settings = Bm3dSettings::from_values(method as f32, strength)?;
        ensure!(!settings.is_off(), "Choose a denoising method.");
        let frame = request.develop(
            Path::new(unsafe { ffi_string(path)? }), settings, lens_ca, prefer_gpu, preview_limit, None,
        )?;
        Ok(Box::into_raw(Box::new(frame)))
    })
}

impl DenoiseRequest {
    pub(crate) fn develop(
        &self, path: &Path, settings: Bm3dSettings, lens_ca: bool, prefer_gpu: bool,
        preview_limit: u32, target: Option<([u32; 2], Option<SourceColor>)>,
    ) -> Result<DenoisedFrame> {
        self.check()?;
        let mut source = load_source(
            path,
            Some((Arc::clone(&self.cancel), 0)),
            RawOptions { lens_ca, match_camera: false },
        )?;
        self.check()?;
        if let Some((size, color)) = target {
            ensure!(
                size == [source.width, source.height] && color.is_some() == source.raw.is_some(),
                "Choose a different photo with the same dimensions and type as the target."
            );
            if let (Some(from), Some(to)) = (source.raw, color)
                && from.white_balance != to.white_balance
            {
                let shift = crate::decode::white_balance::white_shift(from.white_balance, to.white_balance);
                source.rgba.par_iter_mut().for_each(|rgba| {
                    let rgb = shift * glam::Vec3::new(rgba[0], rgba[1], rgba[2]);
                    rgba[..3].copy_from_slice(&rgb.to_array());
                });
            }
            source.raw = color;
        }
        ensure!(
            preview_limit == 0 || source.width.max(source.height) <= preview_limit,
            "This photo exceeds the GPU texture size for a full-resolution preview."
        );
        settings.apply(
            &mut source,
            prefer_gpu,
            || self.check(),
            |fraction| {
                self.progress.fetch_max(
                    (fraction.clamp(0.0, 1.0) * 1000.0) as u32,
                    Ordering::Relaxed,
                );
            },
            || {
                self.progress.store(0, Ordering::Relaxed);
                self.cpu_fallback.store(true, Ordering::Release);
            },
        )?;
        let frame = DenoisedFrame {
            photo_source: target.is_some(),
            width: source.width,
            height: source.height,
            color: source.raw,
            rgba: source
                .rgba
                .into_par_iter()
                .map(|pixel| pixel.map(f16::from_f32))
                .collect(),
        };
        self.check()?;
        self.progress.store(1000, Ordering::Relaxed);
        Ok(frame)
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn bm3d_frame_release(frame: *mut DenoisedFrame) {
    drop(unsafe { Box::from_raw(frame) });
}

const BATCH_ROWS: u32 = 32;
const _: () = assert!(
    bm3d::BLOCK_SIZE == 8
        && bm3d::STRIDE == 6
        && bm3d::MAX_GROUP_SIZE == 16
        && bm3d::SEARCH_WINDOW == 19
);

struct VulkanMatcher<'a> {
    device: &'a wgpu::Device,
    queue: &'a wgpu::Queue,
    width: u32,
    height: u32,
    patch_cols: u32,
    patch_rows: u32,
    planes: [wgpu::Texture; 3],
    output: wgpu::Buffer,
    readback: wgpu::Buffer,
    uniform: wgpu::Buffer,
    pipeline: wgpu::ComputePipeline,
    bindings: wgpu::BindGroup,
}

impl<'a> VulkanMatcher<'a> {
    fn new(
        device: &'a wgpu::Device,
        queue: &'a wgpu::Queue,
        width: u32,
        height: u32,
    ) -> Result<Self> {
        let patch_cols = (width - bm3d::BLOCK_SIZE as u32).div_ceil(bm3d::STRIDE as u32);
        let patch_rows = (height - bm3d::BLOCK_SIZE as u32).div_ceil(bm3d::STRIDE as u32);
        let limits = device.limits();
        let batch_bytes = Self::bytes(patch_cols, patch_rows.min(BATCH_ROWS));
        ensure!(
            width.max(height) <= limits.max_texture_dimension_2d
                && patch_cols <= limits.max_compute_workgroups_per_dimension
                && batch_bytes <= limits.max_storage_buffer_binding_size
                && batch_bytes <= limits.max_buffer_size
                && width.checked_mul(height).is_some(),
            "This image exceeds the Vulkan BM3D device limits. Choose BM3D CPU to export it."
        );
        let planes: [wgpu::Texture; 3] = std::array::from_fn(|_| {
            device.create_texture(&wgpu::TextureDescriptor {
                label: Some("BM3D matching guide"),
                size: wgpu::Extent3d {
                    width,
                    height,
                    depth_or_array_layers: 1,
                },
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format: wgpu::TextureFormat::R32Float,
                usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
                view_formats: &[],
                texture_binding_view_dimension: None,
            })
        });
        let buffer = |label, size, usage| {
            device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size,
                usage,
                mapped_at_creation: false,
            })
        };
        let output = buffer(
            "BM3D match groups",
            batch_bytes,
            wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
        );
        let readback = buffer(
            "BM3D match positions readback",
            batch_bytes,
            wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
        );
        let uniform = buffer(
            "BM3D search settings",
            16,
            wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
        );
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("BM3D block matching"),
            source: wgpu::ShaderSource::Wgsl(include_str!("bm3d_match.wgsl").into()),
        });
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Vulkan BM3D block matching"),
            layout: None,
            module: &shader,
            entry_point: Some("find_groups"),
            compilation_options: Default::default(),
            cache: None,
        });
        let views = planes
            .each_ref()
            .map(|plane| plane.create_view(&Default::default()));
        let bindings = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("BM3D block matching input and output"),
            layout: &pipeline.get_bind_group_layout(0),
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: wgpu::BindingResource::TextureView(&views[0]),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::TextureView(&views[1]),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::TextureView(&views[2]),
                },
                wgpu::BindGroupEntry {
                    binding: 3,
                    resource: output.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 4,
                    resource: uniform.as_entire_binding(),
                },
            ],
        });
        Ok(Self {
            device,
            queue,
            width,
            height,
            patch_cols,
            patch_rows,
            planes,
            output,
            readback,
            uniform,
            pipeline,
            bindings,
        })
    }

    fn bytes(cols: u32, rows: u32) -> u64 {
        u64::from(cols) * u64::from(rows) * size_of::<bm3d::MatchGroup>() as u64
    }

    fn find_groups(
        &self,
        guide: &[Vec<f32>],
        threshold: f32,
        check_cancel: impl Fn() -> Result<()>,
        progress: impl Fn(f32),
    ) -> Result<Vec<bm3d::MatchGroup>> {
        let started = Instant::now();
        for (plane, values) in self.planes.iter().zip(guide) {
            check_cancel()?;
            self.queue.write_texture(
                plane.as_image_copy(),
                bytemuck::cast_slice(values),
                wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(self.width * 4),
                    rows_per_image: Some(self.height),
                },
                plane.size(),
            );
        }
        let mut groups = Vec::with_capacity(self.patch_cols as usize * self.patch_rows as usize);
        for first in (0..self.patch_rows).step_by(BATCH_ROWS as usize) {
            check_cancel()?;
            let rows = (self.patch_rows - first).min(BATCH_ROWS);
            let bytes = Self::bytes(self.patch_cols, rows);
            let search = [self.width, self.height, first, threshold.to_bits()];
            self.queue
                .write_buffer(&self.uniform, 0, bytemuck::bytes_of(&search));
            let mut commands = self.device.create_command_encoder(&Default::default());
            {
                let mut pass = commands.begin_compute_pass(&Default::default());
                pass.set_pipeline(&self.pipeline);
                pass.set_bind_group(0, &self.bindings, &[]);
                pass.dispatch_workgroups(self.patch_cols, rows, 1);
            }
            commands.copy_buffer_to_buffer(&self.output, 0, &self.readback, 0, bytes);
            let submitted = self.queue.submit([commands.finish()]).context("Failed to submit BM3D commands.")?;
            let slice = self.readback.slice(..bytes);
            let (send, receive) = mpsc::channel();
            slice.map_async(wgpu::MapMode::Read, move |result| {
                let _ = send.send(result);
            });
            self.device.poll(wgpu::PollType::Wait {
                submission_index: Some(submitted),
                timeout: Some(Duration::from_secs(30)),
            })?;
            receive
                .recv_timeout(Duration::from_secs(2))
                .context("BM3D GPU matches could not be read.")??;
            {
                let mapped = slice.get_mapped_range()?;
                groups.extend_from_slice(bytemuck::cast_slice(&mapped));
            }
            self.readback.unmap();
            progress((first + rows) as f32 / self.patch_rows as f32);
        }
        if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
            eprintln!(
                "Vulkan BM3D matched {} blocks in {:.3}s",
                groups.len(),
                started.elapsed().as_secs_f64()
            );
        }
        Ok(groups)
    }
}
