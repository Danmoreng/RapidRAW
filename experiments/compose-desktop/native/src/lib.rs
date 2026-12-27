use std::ffi::{CString, c_char, c_int, c_void};
use std::ptr;
use std::slice;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::time::Instant;

use anyhow::{Context, Result, anyhow, ensure};
use wgpu::CurrentSurfaceTexture;

#[cfg(feature = "calibration")]
pub mod calibration;
mod catalog;
mod color_edits;
#[allow(dead_code)]
mod decode;
mod export;
mod denoise;
mod ai {
    pub(crate) use crate::denoise::post as denoise;
    pub(crate) use crate::segmentation::guided_filter;

    pub(crate) mod models {
        use anyhow::Result;
        use ort::session::Session;

        pub const DENOISE_OUTPUT: &str = "output";
        pub const INVALID_OUTPUT: &str = "The AI model returned invalid values";

        pub struct ModelSession(pub Session);

        impl ModelSession {
            pub fn run<T>(&mut self, infer: impl FnOnce(&mut Session) -> Result<T>) -> Result<T> {
                infer(&mut self.0)
            }
        }
    }
}
mod photo_models;
mod export_metadata;
mod frame_cache;
mod global_adjustments;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/retouch/clone_heal.rs"]
mod clone_heal;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/adjustments/guided_perspective_math.rs"]
mod guided_perspective_math;
mod healing;
mod masks;
mod histogram;
mod lens;
mod lut;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/adjustments/lens_profile.rs"]
mod lens_profile;
#[path = "../../../../src-tauri/src/render/lens_warp.rs"]
mod lens_warp;
mod live_scopes;
#[allow(dead_code)]
mod merge;
#[path = "../../../../src-tauri/src/adjustments/line_math.rs"]
mod line_math;
mod monitor;
mod monochrome;
mod people;
mod perspective;
mod platform;
mod preset;
mod raw;
mod recipe;
#[allow(dead_code)]
mod render;
mod renderer;
#[cfg(feature = "calibration")]
mod scope_capture;
#[path = "../../../../src-tauri/src/render/scope_analysis.rs"]
mod scope_analysis;
mod scope_sampler;
mod semantic;
mod segmentation;
mod series;
mod sidecar;
mod source_coordinates;
mod straighten;
#[path = "../../../../src-tauri/src/adjustments/straighten_detection.rs"]
mod straighten_detection;
mod thumbnail;
#[path = "../../../../src-tauri/src/metadata/photo_exif.rs"]
mod photo_exif;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/metadata/tiff_metadata.rs"]
mod tiff_metadata;
mod white_balance_picker;
#[cfg(windows)]
mod window_mode;
mod xmp_fields;

use healing::PreparedHealing;
use histogram::Histogram;
use lut::{SharedLuts, clone_luts};
use monitor::MonitorLut;
use platform::PreviewWindow;
use raw::{RawFrame, ffi_result};
use recipe::Edit;
use renderer::{Picture, Renderer, SourceColor, Viewing, photo_matte, vulkan_instance};

const MAX_CULL_PHOTOS: usize = 6;

fn trace_vulkan<T>(enabled: bool, operation: &str, run: impl FnOnce() -> T) -> T {
    if !enabled {
        return run();
    }
    eprintln!("RapidRAW Vulkan → {operation}");
    let start = Instant::now();
    let result = run();
    eprintln!(
        "RapidRAW Vulkan ← {operation} ({:.2} ms)",
        start.elapsed().as_secs_f64() * 1000.0
    );
    result
}

struct Preview {
    surface: wgpu::Surface<'static>,
    config: wgpu::SurfaceConfiguration,
    device: wgpu::Device,
    queue: wgpu::Queue,
    adapter_name: CString,
    renderer: Renderer,
    picture: Picture,
    denoised: Option<Picture>,
    reference: Renderer,
    before_binding: Option<wgpu::BindGroup>,
    camera: Option<Picture>,
    cull: [Option<CullPicture>; MAX_CULL_PHOTOS],
    monitor: MonitorLut,
    histogram: Option<Histogram>,
    scopes: Option<live_scopes::LiveScopes>,
    modal_dim: f32,
    configured: bool,
    frame_presented: bool,
    device_lost: Arc<AtomicBool>,
    trace: bool,
    trace_vulkan_calls: bool,
    // Drop graphics resources before the native window connection and Vulkan loader.
    _window: PreviewWindow,
    _instance: wgpu::Instance,
}

#[derive(Clone, Copy)]
enum SourceSlot {
    Primary,
    Denoised,
    BrushPhoto,
    Camera,
    Cull(usize),
}

struct CullPicture {
    renderer: Renderer,
    picture: Picture,
}

struct CullPane {
    rect: [u32; 4],
    mode: i32,
    edit: Edit,
    viewing: Viewing,
}

#[derive(Clone, Copy, PartialEq)]
enum Compare {
    Off,
    Before,
    Camera,
    BeforeSplit,
    CameraSplit,
    BeforeTopBottom,
    BeforeSideBySide,
    CameraTopBottom,
    CameraSideBySide,
}

impl Compare {
    fn from_code(code: c_int) -> Result<Self> {
        match code {
            0 => Ok(Self::Off),
            1 => Ok(Self::Before),
            2 => Ok(Self::Camera),
            3 => Ok(Self::BeforeSplit),
            4 => Ok(Self::CameraSplit),
            5 => Ok(Self::BeforeTopBottom),
            6 => Ok(Self::BeforeSideBySide),
            7 => Ok(Self::CameraTopBottom),
            8 => Ok(Self::CameraSideBySide),
            _ => Err(anyhow!("Invalid comparison view.")),
        }
    }

    fn camera(self) -> bool {
        matches!(self, Self::Camera | Self::CameraSplit | Self::CameraTopBottom | Self::CameraSideBySide)
    }

    fn horizontal(self) -> bool {
        matches!(self, Self::BeforeTopBottom | Self::CameraTopBottom)
    }

    fn side_by_side(self) -> bool {
        matches!(self, Self::BeforeSideBySide | Self::CameraSideBySide)
    }
}

impl Preview {
    fn new(
        window: *mut c_void,
        clip_window: *mut c_void,
        trace_vulkan_calls: bool,
        luts: Option<SharedLuts>,
    ) -> Result<Self> {
        let instance = trace_vulkan(trace_vulkan_calls, "preview.instance", vulkan_instance);
        let window = PreviewWindow::new(window, clip_window)?;
        // The window connection and AWT Canvas peer remain alive until preview_destroy.
        let surface = trace_vulkan(trace_vulkan_calls, "preview.surface", || unsafe { window.surface(&instance) })?;
        let adapter = trace_vulkan(trace_vulkan_calls, "preview.adapter", || {
            pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
                compatible_surface: Some(&surface),
                power_preference: wgpu::PowerPreference::HighPerformance,
                ..Default::default()
            }))
        })?;
        let mut config = surface
            .get_default_config(&adapter, 1, 1)
            .ok_or_else(|| anyhow!("The Vulkan adapter cannot present to this window."))?;
        config.format = surface
            .get_capabilities(&adapter)
            .formats
            .into_iter()
            .find(wgpu::TextureFormat::has_srgb_suffix)
            .ok_or_else(|| anyhow!("The surface has no sRGB format."))?;
        let info = adapter.get_info();
        eprintln!(
            "RapidRAW preview: {} ({:?}, {:?}, {} {}), {:?}",
            info.name, info.backend, info.device_type, info.driver, info.driver_info, config.format
        );
        let (device, queue) = trace_vulkan(trace_vulkan_calls, "preview.device", || {
            pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
                required_limits: wgpu::Limits::default().using_resolution(adapter.limits()),
                ..Default::default()
            }))
        })?;
        let device_lost = Arc::new(AtomicBool::new(false));
        let lost = Arc::clone(&device_lost);
        device.set_device_lost_callback(move |_, message| {
            lost.store(true, Ordering::Release);
            if !message.is_empty() {
                eprintln!("RapidRAW Vulkan device lost: {message}");
            }
        });
        let monitor = trace_vulkan(trace_vulkan_calls, "preview.monitor", || MonitorLut::new(&window, &device, &queue));
        let renderer = trace_vulkan(trace_vulkan_calls, "preview.pipeline", || {
            Renderer::new(&device, config.format, "fragment_main", luts)
        });
        let reference = renderer.with_separate_parameters(&device);
        let picture = renderer.picture(
            &device,
            1,
            1,
            wgpu::TextureFormat::Rgba8UnormSrgb,
            None,
            Some(&monitor.view),
        )?;
        Ok(Self {
            surface,
            config,
            device,
            queue,
            adapter_name: CString::new(format!("{} ({:?})", info.name.replace('\0', ""), info.backend))
                .unwrap_or_default(),
            renderer,
            picture,
            denoised: None,
            reference,
            before_binding: None,
            cull: std::array::from_fn(|_| None),
            camera: None,
            monitor,
            histogram: None,
            scopes: None,
            modal_dim: 0.0,
            configured: false,
            frame_presented: false,
            device_lost,
            trace: std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some(),
            trace_vulkan_calls,
            _window: window,
            _instance: instance,
        })
    }

    fn upload(
        &mut self,
        width: u32,
        height: u32,
        rgba: &[u8],
        color: Option<SourceColor>,
        slot: SourceSlot,
    ) -> Result<()> {
        self.check_device()?;
        let start = Instant::now();
        let format = if color.is_some() || matches!(slot, SourceSlot::Denoised | SourceSlot::BrushPhoto) {
            wgpu::TextureFormat::Rgba16Float
        } else {
            wgpu::TextureFormat::Rgba8UnormSrgb
        };
        let cull_renderer = if let SourceSlot::Cull(index) = slot {
            ensure!(index < MAX_CULL_PHOTOS, "Invalid comparison slot.");
            Some(self.renderer.with_separate_parameters(&self.device))
        } else {
            None
        };
        let renderer = cull_renderer.as_ref().unwrap_or(match slot {
            SourceSlot::Camera => &self.reference,
            _ => &self.renderer,
        });
        let mut picture = trace_vulkan(self.trace_vulkan_calls, "preview.create_source", || {
            renderer.picture(
                &self.device,
                width,
                height,
                format,
                color,
                Some(&self.monitor.view),
            )
        })?;
        trace_vulkan(self.trace_vulkan_calls, "preview.upload_source", || {
            let target_airlight = matches!(slot, SourceSlot::BrushPhoto)
                .then(|| self.denoised.as_ref().unwrap_or(&self.picture).airlight);
            picture.upload(&self.queue, rgba, target_airlight);
        });
        self.check_device()?;
        match slot {
            SourceSlot::Camera => self.camera = Some(picture),
            SourceSlot::Denoised | SourceSlot::BrushPhoto => self.denoised = Some(picture),
            SourceSlot::Cull(index) => {
                self.cull[index] = cull_renderer.map(|renderer| CullPicture { renderer, picture });
            }
            SourceSlot::Primary => {
                self.before_binding = Some(self.reference.bind_picture(
                    &self.device,
                    &picture,
                    &self.monitor.view,
                ));
                self.picture = picture;
                self.denoised = None;
                self.camera = None;
            }
        }
        if self.trace {
            let role = match slot {
                SourceSlot::Primary => "primary".to_owned(),
                SourceSlot::Denoised => "BM3D".to_owned(),
                SourceSlot::BrushPhoto => "photo brush source".to_owned(),
                SourceSlot::Camera => "camera reference".to_owned(),
                SourceSlot::Cull(index) => format!("comparison pane {}", index + 1),
            };
            eprintln!(
                "Uploaded {width}x{height} {:?} {role} source in {:.0} ms",
                format,
                start.elapsed().as_secs_f64() * 1000.0
            );
        }
        Ok(())
    }

    fn check_device(&self) -> Result<()> {
        ensure!(
            !self.device_lost.load(Ordering::Acquire),
            "The Vulkan preview device was lost."
        );
        Ok(())
    }

    fn reference_edit(edit: Edit, camera: bool) -> Edit {
        Edit {
            crop: edit.crop,
            angle: edit.angle,
            quarter_turns: edit.quarter_turns,
            perspective: edit.perspective,
            agx: !camera && edit.agx,
            raw_profile: if camera { None } else { edit.raw_profile },
            lens_corrections: if camera { 0 } else { edit.lens_corrections },
            lens_distortion_adjustment: edit.lens_distortion_adjustment,
            lens_vignetting_adjustment: edit.lens_vignetting_adjustment,
            ..Edit::default()
        }
    }

    fn reference_picture(
        &self,
        edit: Edit,
        compare: Compare,
        mode: u32,
    ) -> Result<(&Picture, &wgpu::BindGroup, Edit, u32)> {
        if compare.camera() {
            let camera = self
                .camera
                .as_ref()
                .ok_or_else(|| anyhow!("The camera JPEG is still loading."))?;
            return Ok((
                camera,
                camera.bindings(),
                Self::reference_edit(edit, true),
                5,
            ));
        }
        let before = self
            .before_binding
            .as_ref()
            .ok_or_else(|| anyhow!("The photo is still loading."))?;
        Ok((
            &self.picture,
            before,
            Self::reference_edit(edit, false),
            mode,
        ))
    }

    fn draw(
        &mut self,
        extents: [u32; 2],
        surface_size: [u32; 2],
        edit: Edit,
        mut viewing: Viewing,
        mode: u32,
        compare: Compare,
        cull: &[CullPane],
    ) -> Result<()> {
        self.frame_presented = false;
        self.check_device()?;
        // Fetch new LUT assets before acquiring a presentation texture.
        let _ready_lut = self.renderer.prepare_preview_lut(edit.lut);
        let _ready_cull_luts: Vec<_> = cull.iter().zip(&self.cull).filter_map(|(pane, picture)| {
            picture.as_ref()?.renderer.prepare_preview_lut(pane.edit.lut)
        }).collect();
        let start = Instant::now();
        let [width, height] = extents;
        let [surface_width, surface_height] = surface_size;
        if self.trace_vulkan_calls {
            eprintln!(
                "RapidRAW Vulkan frame viewport={width}x{height} surface={surface_width}x{surface_height} mode={mode} compare={} panes={}",
                compare as u32,
                cull.len()
            );
        }
        if !self.configured
            || self.config.width != surface_width
            || self.config.height != surface_height
        {
            self.config.width = surface_width;
            self.config.height = surface_height;
            trace_vulkan(self.trace_vulkan_calls, "surface.configure", || {
                self.surface.configure(&self.device, &self.config);
            });
            self.configured = true;
            self.check_device()?;
            if self.trace {
                eprintln!("Vulkan surface configured {surface_width}x{surface_height}");
            }
        }
        let mut frame = trace_vulkan(self.trace_vulkan_calls, "surface.acquire", || {
            self.surface.get_current_texture()
        });
        self.check_device()?;
        if matches!(
            frame,
            CurrentSurfaceTexture::Outdated | CurrentSurfaceTexture::Lost
        ) {
            trace_vulkan(self.trace_vulkan_calls, "surface.reconfigure", || {
                self.surface.configure(&self.device, &self.config);
            });
            self.check_device()?;
            frame = trace_vulkan(self.trace_vulkan_calls, "surface.acquire_retry", || {
                self.surface.get_current_texture()
            });
            self.check_device()?;
        }
        let frame = match frame {
            CurrentSurfaceTexture::Success(frame) | CurrentSurfaceTexture::Suboptimal(frame) => {
                frame
            }
            CurrentSurfaceTexture::Occluded
            | CurrentSurfaceTexture::Timeout
            | CurrentSurfaceTexture::Outdated => return Ok(()),
            error => return Err(anyhow!("Could not acquire presentation texture: {error:?}")),
        };
        viewing.monitor = self.monitor.active;
        viewing.modal_dim = self.modal_dim;
        let matte = photo_matte(self.modal_dim);
        let view = frame.texture.create_view(&Default::default());
        let mut commands = self.device.create_command_encoder(&Default::default());
        let picture = self.denoised.as_ref().unwrap_or(&self.picture);
        if self.denoised.is_some() {
            viewing.geometry = Some([self.picture.extent.width, self.picture.extent.height]);
        }
        if !cull.is_empty() {
            let mut clear = Some(matte);
            for (index, pane) in cull.iter().enumerate() {
                if pane.mode == 0 {
                    continue;
                }
                let CullPicture { renderer, picture } = self.cull[index]
                    .as_ref()
                    .context("A comparison photo is still loading.")?;
                let [x, y, pane_width, pane_height] = pane.rect;
                let pane_viewing = Viewing {
                    monitor: self.monitor.active,
                    modal_dim: self.modal_dim,
                    origin_x: x,
                    origin_y: y,
                    ..pane.viewing
                };
                renderer.update(
                    &self.queue,
                    [pane_width, pane_height],
                    picture,
                    pane.edit,
                    pane_viewing,
                    pane.mode as u32,
                );
                renderer.render_layer(
                    &mut commands,
                    &view,
                    picture.bindings(),
                    clear.take(),
                    Some(pane.rect),
                );
            }
            if clear.is_some() {
                self.renderer
                    .update(&self.queue, extents, &self.picture, edit, viewing, 0);
                self.renderer.render_layer(
                    &mut commands, &view, self.picture.bindings(), Some(matte),
                    Some([0, 0, width, height]),
                );
            }
        } else if compare == Compare::Off {
            self.renderer
                .update(&self.queue, extents, picture, edit, viewing, mode);
            self.renderer.render_layer(
                &mut commands, &view, picture.bindings(), Some(matte),
                Some([0, 0, width, height]),
            );
        } else {
            let (reference, bindings, reference_edit, reference_mode) =
                self.reference_picture(edit, compare, mode)?;
            let mut ref_viewing = viewing;
            ref_viewing.geometry = Some([self.picture.extent.width, self.picture.extent.height]);
            let mut pane_extent = extents;
            let mut reference_rect = [0, 0, width, height];
            let edit_rect = if compare.side_by_side() && width >= 4 {
                let pane_width = (width - 2) / 2;
                viewing.origin_x = pane_width + 2;
                pane_extent[0] = pane_width;
                reference_rect[2] = pane_width;
                Some([viewing.origin_x, 0, pane_width, height])
            } else if let Some(split) = viewing.split {
                if viewing.split_horizontal {
                    reference_rect[3] = split;
                    Some([0, split, width, height - split])
                } else {
                    reference_rect[2] = split;
                    Some([split, 0, width - split, height])
                }
            } else {
                None
            };
            self.reference.update(
                &self.queue,
                pane_extent,
                reference,
                reference_edit,
                ref_viewing,
                reference_mode,
            );
            self.reference.render_layer(
                &mut commands,
                &view,
                bindings,
                Some(matte),
                Some(reference_rect),
            );
            if let Some(rect) = edit_rect {
                self.renderer
                    .update(&self.queue, pane_extent, picture, edit, viewing, mode);
                self.renderer.render_layer(
                    &mut commands,
                    &view,
                    picture.bindings(),
                    None,
                    Some(rect),
                );
            }
        }
        let commands = trace_vulkan(self.trace_vulkan_calls, "preview.finish_commands", || {
            commands.finish()
        });
        trace_vulkan(self.trace_vulkan_calls, "preview.submit", || {
            self.queue.submit([commands])
        }).context("Failed to submit preview commands.")?;
        self.check_device()?;
        trace_vulkan(self.trace_vulkan_calls, "surface.present", || {
            self.queue.present(frame)
        });
        self.check_device()?;
        self.frame_presented = true;
        if self.trace {
            let source = if !cull.is_empty() {
                eprintln!(
                    "photo_comparison panes: {}/{} transforms={:?}",
                    cull.iter().filter(|pane| pane.mode != 0).count(),
                    cull.len(),
                    cull.iter()
                        .map(|pane| (pane.viewing.zoom, pane.viewing.pan))
                        .collect::<Vec<_>>()
                );
                "photo_comparison"
            } else {
                match (compare, mode) {
                    (Compare::Camera, _) => "camera_reference",
                    (Compare::CameraSplit, _) => "camera_raw_split",
                    (Compare::Before, _) => "before_preview",
                    (Compare::BeforeSplit, _) => "before_after_split",
                    (Compare::BeforeTopBottom, _) => "before_after_top_bottom",
                    (Compare::BeforeSideBySide, _) => "before_after_side_by_side",
                    (Compare::CameraTopBottom, _) => "camera_raw_top_bottom",
                    (Compare::CameraSideBySide, _) => "camera_raw_side_by_side",
                    (_, 3) => "developed_preview",
                    (_, 4) => "jpeg_companion",
                    _ => "preview",
                }
            };
            eprintln!(
                "{source}: presented {width}x{height} at {:+.2} EV mode={mode}, compare={}, grid={}, zoom={}, {:.2} ms on render thread",
                edit.exposure,
                compare as u32,
                viewing.grid,
                viewing.zoom,
                start.elapsed().as_secs_f64() * 1000.0
            );
        }
        Ok(())
    }
}

#[unsafe(no_mangle)]
extern "C" fn preview_create(window: *mut c_void, clip_window: *mut c_void) -> *mut Preview {
    unsafe { preview_create_v2(window, clip_window, ptr::null()) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_create_v2(
    window: *mut c_void,
    clip_window: *mut c_void,
    luts: *const SharedLuts,
) -> *mut Preview {
    let luts = unsafe { clone_luts(luts) };
    ffi_result(ptr::null_mut(), || {
        let trace = std::env::var_os("RAPIDRAW_VULKAN_DIAGNOSTICS").is_some_and(|v| v == "1");
        let preview = trace_vulkan(trace, "preview.create", || {
            Preview::new(window, clip_window, trace, luts)
        })?;
        Ok(Box::into_raw(Box::new(preview)))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload(
    preview: *mut Preview,
    width: c_int,
    height: c_int,
    rgba: *const u8,
    length: c_int,
) -> c_int {
    upload_raster(preview, width, height, rgba, length, SourceSlot::Primary)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_frame_presented(preview: &Preview) -> c_int {
    c_int::from(preview.frame_presented)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload_camera(
    preview: *mut Preview,
    width: c_int,
    height: c_int,
    rgba: *const u8,
    length: c_int,
) -> c_int {
    upload_raster(preview, width, height, rgba, length, SourceSlot::Camera)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload_cull_raster(
    preview: *mut Preview,
    index: u32,
    width: c_int,
    height: c_int,
    rgba: *const u8,
    length: c_int,
) -> c_int {
    upload_raster(
        preview,
        width,
        height,
        rgba,
        length,
        SourceSlot::Cull(index as usize),
    )
}

fn upload_raster(
    preview: *mut Preview,
    width: c_int,
    height: c_int,
    rgba: *const u8,
    length: c_int,
    slot: SourceSlot,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !preview.is_null()
                && !rgba.is_null()
                && width > 0
                && height > 0
                && length > 0
                && i64::from(width) * i64::from(height) == i64::from(length) / 4
                && length % 4 == 0,
            "Invalid raster preview dimensions."
        );
        // The JVM holds the source array through this synchronous upload.
        let rgba = unsafe { slice::from_raw_parts(rgba, length as usize) };
        unsafe { &mut *preview }.upload(width as u32, height as u32, rgba, None, slot)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload_raw(preview: *mut Preview, raw: *const RawFrame) -> c_int {
    upload_raw(preview, raw, SourceSlot::Primary)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload_bm3d(
    preview: *mut Preview, frame: *const denoise::DenoisedFrame,
) -> c_int {
    ffi_result(1, || {
        let preview = unsafe { preview.as_mut() }.context("The viewport is unavailable.")?;
        if let Some(frame) = unsafe { frame.as_ref() } {
            // BM3D caches sensor pixels independently of corrections. Use the
            // current RAW lens profile even when a cached frame predates it.
            let color = frame.color.map(|mut color| {
                if let Some(raw) = preview.picture.color {
                    color.lens = raw.lens;
                    color.camera_match = raw.camera_match;
                }
                color
            });
            let slot = if frame.photo_source { SourceSlot::BrushPhoto } else { SourceSlot::Denoised };
            preview.upload(frame.width, frame.height, bytemuck::cast_slice(&frame.rgba), color, slot)?;
        } else {
            preview.denoised = None;
        }
        Ok(0)
    })
}

#[unsafe(no_mangle)]
extern "C" fn preview_adapter_name(preview: &Preview) -> *const c_char {
    preview.adapter_name.as_ptr()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_texture_limit(preview: &Preview) -> u32 {
    preview.device.limits().max_texture_dimension_2d
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload_cull_raw(
    preview: *mut Preview,
    index: u32,
    raw: *const RawFrame,
) -> c_int {
    upload_raw(preview, raw, SourceSlot::Cull(index as usize))
}

fn upload_raw(preview: *mut Preview, raw: *const RawFrame, slot: SourceSlot) -> c_int {
    ffi_result(1, || {
        ensure!(
            !preview.is_null() && !raw.is_null(),
            "Invalid RAW preview handle."
        );
        let raw = unsafe { &*raw };
        unsafe { &mut *preview }.upload(
            raw.width,
            raw.height,
            bytemuck::cast_slice(&raw.rgba),
            Some(raw.color),
            slot,
        )?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_clear_cull(preview: *mut Preview) {
    if let Some(preview) = unsafe { preview.as_mut() } {
        preview.cull.fill_with(|| None);
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_apply_healing(
    preview: *mut Preview,
    cull_index: c_int,
    patch: *const PreparedHealing,
) -> c_int {
    ffi_result(1, || {
        let preview = unsafe { preview.as_mut() }.context("The viewport is unavailable.")?;
        preview.check_device()?;
        let (renderer, picture) = if cull_index == -1 {
            (&preview.renderer, preview.denoised.as_mut().unwrap_or(&mut preview.picture))
        } else {
            let pane = preview
                .cull
                .get_mut(cull_index as usize)
                .and_then(Option::as_mut)
                .context("The comparison source is unavailable.")?;
            (&pane.renderer, &mut pane.picture)
        };
        let bytes = trace_vulkan(preview.trace_vulkan_calls, "preview.upload_healing", || {
            renderer.apply_healing(
                &preview.device,
                &preview.queue,
                picture,
                unsafe { patch.as_ref() },
                Some(&preview.monitor.view),
            )
        })?;
        if preview.trace {
            eprintln!("Healing patch uploaded: {bytes} bytes");
        }
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_set_local_masks(
    preview: *mut Preview, cull_index: c_int, json: *const c_char, overlay: c_int,
) -> c_int {
    ffi_result(1, || {
        let preview = unsafe { preview.as_ref() }.context("The viewport is unavailable.")?;
        preview.check_device()?;
        let layers = masks::parse_work(unsafe { raw::ffi_string(json)? })?.masks;
        let (renderer, picture) = if cull_index == -1 {
            (&preview.renderer, preview.denoised.as_ref().unwrap_or(&preview.picture))
        } else {
            let pane = preview.cull.get(cull_index as usize).and_then(Option::as_ref)
                .context("The comparison source is unavailable.")?;
            (&pane.renderer, &pane.picture)
        };
        renderer.set_local_masks(&preview.queue, picture, layers, usize::try_from(overlay).ok())?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_set_local_parameters(
    preview: *mut Preview, parameters: *const [f32; 8], count: usize, overlay: c_int,
) -> c_int {
    ffi_result(1, || {
        let preview = unsafe { preview.as_ref() }.context("The viewport is unavailable.")?;
        ensure!(count > 0 && count <= masks::MAX_MASKS && !parameters.is_null(), "Invalid local parameters.");
        let parameters = unsafe { std::slice::from_raw_parts(parameters, count) };
        preview.renderer.set_local_parameters(parameters, None, usize::try_from(overlay).ok())?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_set_local_parameters_v2(
    preview: *mut Preview, parameters: *const [f32; 8], ranges: *const [f32; 8], count: usize, overlay: c_int,
) -> c_int {
    ffi_result(1, || {
        let preview = unsafe { preview.as_ref() }.context("The viewport is unavailable.")?;
        ensure!(
            count > 0 && count <= masks::MAX_MASKS && !parameters.is_null() && !ranges.is_null(),
            "Invalid local parameters."
        );
        preview.renderer.set_local_parameters(
            unsafe { std::slice::from_raw_parts(parameters, count) },
            Some(unsafe { std::slice::from_raw_parts(ranges, count) }),
            usize::try_from(overlay).ok(),
        )?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_set_modal_dim(preview: *mut Preview, dim: f32) {
    if let Some(preview) = unsafe { preview.as_mut() } {
        preview.modal_dim = dim.clamp(0.0, 1.0);
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_draw_cull(
    preview: *mut Preview,
    extent: *const [u32; 4],
    count: u32,
    rectangles: *const [u32; 4],
    modes: *const c_int,
    edits: *const f32,
    edit_length: usize,
    transforms: *const [f32; 3],
    focused: u32,
) -> c_int {
    ffi_result(1, || {
        let count = count as usize;
        ensure!(
            !preview.is_null()
                && !extent.is_null()
                && !rectangles.is_null()
                && !modes.is_null()
                && !edits.is_null()
                && !transforms.is_null()
                && Edit::accepts_length(edit_length)
                && (2..=MAX_CULL_PHOTOS).contains(&count)
                && (focused as usize) < count,
            "Invalid comparison parameters."
        );
        let [width, height, surface_width, surface_height] = unsafe { *extent };
        ensure!(
            width > 0 && height > 0 && surface_width >= width && surface_height >= height,
            "Invalid comparison dimensions."
        );
        let mut panes = Vec::with_capacity(count);
        for index in 0..count {
            let rect = unsafe { *rectangles.add(index) };
            let [x, y, w, h] = rect;
            let mode = unsafe { *modes.add(index) };
            let transform = unsafe { *transforms.add(index) };
            ensure!(
                x < width
                    && w > 0
                    && w <= width - x
                    && y < height
                    && h > 0
                    && h <= height - y
                    && matches!(mode, 0 | 2..=4)
                    && transform.iter().all(|value| value.is_finite()),
                "Invalid comparison pane."
            );
            let [zoom, pan_x, pan_y] = transform;
            panes.push(CullPane {
                rect,
                mode,
                edit: unsafe { Edit::read_wire(edits.add(index * edit_length), edit_length) }?,
                viewing: Viewing {
                    zoom,
                    pan: [pan_x, pan_y],
                    focused: index == focused as usize,
                    ..Viewing::default()
                },
            });
        }
        unsafe { &mut *preview }.draw(
            [width, height],
            [surface_width, surface_height],
            Edit::default(),
            Viewing::default(),
            0,
            Compare::Off,
            &panes,
        )?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_draw_v4(
    preview: *mut Preview,
    width: c_int,
    height: c_int,
    surface_width: c_int,
    surface_height: c_int,
    settings: *const f32,
    edit_length: usize,
    view: *const [f32; 12],
    mode: c_int,
    view_flags: c_int,
    compare: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !preview.is_null()
                && width > 0
                && height > 0
                && surface_width >= width
                && surface_height >= height
                && !settings.is_null()
                && Edit::accepts_length(edit_length)
                && !view.is_null()
                && (0..=4).contains(&mode),
            "Invalid viewport parameters."
        );
        let edit = unsafe { Edit::read_wire(settings, edit_length) }?;
        let values = unsafe { *view };
        ensure!(
            values.iter().all(|value| value.is_finite()),
            "Viewport values must be finite."
        );
        let [zoom, x, y, left, top, right, bottom, split, x1, y1, x2, y2] = values;
        let compare = Compare::from_code(compare)?;
        let horizontal = compare.horizontal();
        let wipe = horizontal || matches!(compare, Compare::BeforeSplit | Compare::CameraSplit);
        let limit = if horizontal { height } else { width };
        let grid = match (view_flags >> 7) & 0xf {
            // Keep the old grid flags readable for callers supplying no enum value.
            0 if right > left && bottom > top => u8::from(view_flags & 64 == 0),
            0 => u8::from(view_flags & 1 != 0),
            code @ 1..=8 => (code - 1) as u8,
            _ => 0,
        };
        let viewing = Viewing {
            zoom,
            pan: [x, y],
            draft: [left, top, right, bottom],
            horizon: [x1, y1, x2, y2],
            grid,
            clipping: view_flags & 2 != 0,
            drawing_perspective: view_flags & 4 != 0,
            brush: view_flags & 8 != 0,
            mask_guide: if view_flags & 32 != 0 { 2 } else { u8::from(view_flags & 16 != 0) },
            split: (wipe && split >= 1.0 && split < limit as f32).then_some(split as u32),
            split_horizontal: horizontal,
            ..Default::default()
        };
        unsafe { &mut *preview }.draw(
            [width as u32, height as u32],
            [surface_width as u32, surface_height as u32],
            edit,
            viewing,
            mode as u32,
            compare,
            &[],
        )?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_start_histogram_v3(
    preview: *mut Preview,
    settings: *const f32,
    edit_length: usize,
    mode: c_int,
    compare: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !preview.is_null()
                && !settings.is_null()
                && Edit::accepts_length(edit_length)
                && (2..=4).contains(&mode),
            "Invalid histogram request."
        );
        let preview = unsafe { &mut *preview };
        preview.check_device()?;
        let edit = unsafe { Edit::read_wire(settings, edit_length) }?;
        let compare = Compare::from_code(compare)?;
        let (picture, edit, mode) = match compare {
            Compare::Before => (
                &preview.picture,
                Preview::reference_edit(edit, false),
                mode as u32,
            ),
            Compare::Camera => (
                preview
                    .camera
                    .as_ref()
                    .ok_or_else(|| anyhow!("The camera JPEG is still loading."))?,
                Preview::reference_edit(edit, true),
                5,
            ),
            _ => (preview.denoised.as_ref().unwrap_or(&preview.picture), edit, mode as u32),
        };
        let _ready_lut = preview.renderer.prepare_preview_lut(edit.lut);
        preview.renderer.update(
            &preview.queue,
            [1, 1],
            picture,
            edit,
            Viewing {
                geometry: Some([preview.picture.extent.width, preview.picture.extent.height]),
                silence_masks: compare == Compare::Before || mode == 5,
                ..Default::default()
            },
            mode,
        );
        trace_vulkan(preview.trace_vulkan_calls, "histogram.submit", || {
            let histogram = preview.histogram.get_or_insert_with(|| {
                trace_vulkan(preview.trace_vulkan_calls, "histogram.create", || Histogram::new(&preview.device))
            });
            histogram.start(
                &preview.device,
                &preview.queue,
                &preview.renderer,
                picture,
                compare == Compare::Before,
            )
        })?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_poll_histogram(
    preview: *mut Preview,
    destination: *mut [u32; histogram::WORDS],
) -> c_int {
    ffi_result(-1, || {
        ensure!(
            !preview.is_null() && !destination.is_null(),
            "Invalid histogram output."
        );
        let preview = unsafe { &mut *preview };
        preview.check_device()?;
        let Some(histogram) = preview.histogram.as_mut() else { return Ok(0) };
        let ready = trace_vulkan(preview.trace_vulkan_calls, "histogram.poll", || {
            histogram.poll(&preview.device, unsafe { &mut *destination })
        })?;
        Ok(i32::from(ready))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_start_scope(
    preview: *mut Preview,
    settings: *const f32,
    edit_length: usize,
    mode: c_int,
    compare: c_int,
    kind: c_int,
    mask: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !preview.is_null() && !settings.is_null() && Edit::accepts_length(edit_length)
                && (2..=4).contains(&mode) && mask >= -1,
            "Invalid scope request."
        );
        let preview = unsafe { &mut *preview };
        preview.check_device()?;
        let edit = unsafe { Edit::read_wire(settings, edit_length) }?;
        let compare = Compare::from_code(compare)?;
        let kind = live_scopes::ScopeKind::from_code(kind)?;
        let mask = usize::try_from(mask).ok();
        ensure!(mask.is_none_or(|index| index < preview.renderer.local_mask_count()) &&
            (mask.is_none() || !matches!(compare, Compare::Before | Compare::Camera)),
            "The requested mask is unavailable for this comparison.");
        let (picture, edit, mode) = match compare {
            Compare::Before => (&preview.picture, Preview::reference_edit(edit, false), mode as u32),
            Compare::Camera => (
                preview.camera.as_ref().context("The camera JPEG is still loading.")?,
                Preview::reference_edit(edit, true),
                5,
            ),
            _ => (preview.denoised.as_ref().unwrap_or(&preview.picture), edit, mode as u32),
        };
        let geometry = [preview.picture.extent.width, preview.picture.extent.height];
        let size = scope_sampler::sample_size(edit, geometry[0], geometry[1]);
        let _ready_lut = preview.renderer.prepare_preview_lut(edit.lut);
        preview.renderer.update(
            &preview.queue, size, picture, edit,
            Viewing {
                geometry: Some(geometry),
                analysis_mask: mask,
                silence_masks: compare == Compare::Before || mode == 5,
                ..Viewing::default()
            },
            mode,
        );
        let device = &preview.device;
        let scopes = preview.scopes.get_or_insert_with(|| live_scopes::LiveScopes::new(device));
        trace_vulkan(preview.trace_vulkan_calls, "scope.submit", || {
            scopes.start(device, &preview.queue, &preview.renderer, picture, compare == Compare::Before, size, kind)
        })?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_poll_scope(
    preview: *mut Preview,
    destination: *mut u8,
    length: usize,
    counters: *mut [f64; 3],
) -> c_int {
    ffi_result(-1, || {
        ensure!(!preview.is_null() && !destination.is_null() && !counters.is_null()
            && length == live_scopes::PLANE_BYTES, "Invalid scope output.");
        let preview = unsafe { &mut *preview };
        preview.check_device()?;
        let Some(scopes) = preview.scopes.as_mut() else { return Ok(0) };
        let result = trace_vulkan(preview.trace_vulkan_calls, "scope.poll", || scopes.poll(&preview.device))?;
        let Some(plane) = result else { return Ok(0) };
        ensure!(plane.rgba.len() == length, "Invalid scope plane size.");
        unsafe {
            ptr::copy_nonoverlapping(plane.rgba.as_ptr(), destination, length);
            *counters = [plane.readback_bytes as f64, plane.valid_pixels as f64, plane.covered_pixels];
        }
        Ok(1)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_destroy(preview: *mut Preview) {
    // The render worker closes the Vulkan surface before AWT disposes of the Canvas.
    let _ = ffi_result(1, || {
        let preview = unsafe { Box::from_raw(preview) };
        trace_vulkan(preview.trace_vulkan_calls, "preview.destroy", || drop(preview));
        Ok(0)
    });
}
