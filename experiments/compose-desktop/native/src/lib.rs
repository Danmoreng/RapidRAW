use std::ffi::{c_int, c_ulong, c_void};
use std::ptr::{self, NonNull};
use std::slice;
use std::time::Instant;

use anyhow::{Result, anyhow, ensure};
use raw_window_handle::{RawDisplayHandle, RawWindowHandle, XlibDisplayHandle, XlibWindowHandle};
use wgpu::CurrentSurfaceTexture;

mod color_edits;
#[allow(dead_code)]
mod decode;
mod export;
mod histogram;
mod lens;
#[allow(dead_code)]
#[path = "../../../../src-tauri/src/adjustments/lens_profile.rs"]
mod lens_profile;
#[path = "../../../../src-tauri/src/render/lens_warp.rs"]
mod lens_warp;
mod monitor;
mod preset;
mod raw;
mod recipe;
#[allow(dead_code)]
mod render;
mod renderer;
mod sidecar;
mod white_balance_picker;

use histogram::Histogram;
use monitor::MonitorLut;
use raw::{RawFrame, ffi_result};
use recipe::Edit;
use renderer::{Picture, Renderer, SourceColor, Viewing, vulkan_instance};

#[link(name = "X11")]
unsafe extern "C" {
    fn XOpenDisplay(name: *const std::ffi::c_char) -> *mut c_void;
    fn XDefaultScreen(display: *mut c_void) -> c_int;
    fn XCloseDisplay(display: *mut c_void) -> c_int;
    fn XSetWindowBackground(display: *mut c_void, window: c_ulong, pixel: c_ulong) -> c_int;
    fn XFlush(display: *mut c_void) -> c_int;
}

struct X11Display(NonNull<c_void>);

impl X11Display {
    fn open() -> Result<Self> {
        NonNull::new(unsafe { XOpenDisplay(ptr::null()) })
            .map(Self)
            .ok_or_else(|| anyhow!("Could not open the X11 display."))
    }
}

impl Drop for X11Display {
    fn drop(&mut self) {
        unsafe { XCloseDisplay(self.0.as_ptr()) };
    }
}

struct Preview {
    surface: wgpu::Surface<'static>,
    config: wgpu::SurfaceConfiguration,
    device: wgpu::Device,
    queue: wgpu::Queue,
    renderer: Renderer,
    picture: Picture,
    monitor: MonitorLut,
    histogram: Histogram,
    configured: bool,
    trace: bool,
    // Resources and surface are dropped before the X connection.
    _display: X11Display,
    // The Vulkan loader must remain alive while X11 runs its driver close hooks.
    _instance: wgpu::Instance,
}

impl Preview {
    fn new(window: c_ulong, clip_window: c_ulong) -> Result<Self> {
        let display = X11Display::open()?;
        // The X11 child made visible by a moving clip must match the cleared swapchain.
        unsafe {
            for child in [window, clip_window]
                .into_iter()
                .filter(|child| *child != 0)
            {
                XSetWindowBackground(display.0.as_ptr(), child, 0x232323);
            }
            XFlush(display.0.as_ptr());
        }
        let screen = unsafe { XDefaultScreen(display.0.as_ptr()) };
        let instance = vulkan_instance();
        // The AWT Canvas peer is alive until preview_destroy.
        let surface = unsafe {
            instance.create_surface_unsafe(wgpu::SurfaceTargetUnsafe::RawHandle {
                raw_display_handle: Some(RawDisplayHandle::Xlib(XlibDisplayHandle::new(
                    Some(display.0),
                    screen,
                ))),
                raw_window_handle: RawWindowHandle::Xlib(XlibWindowHandle::new(window)),
            })
        }?;
        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            compatible_surface: Some(&surface),
            power_preference: wgpu::PowerPreference::HighPerformance,
            ..Default::default()
        }))?;
        let mut config = surface
            .get_default_config(&adapter, 1, 1)
            .ok_or_else(|| anyhow!("The Vulkan adapter cannot present to this window."))?;
        config.format = surface
            .get_capabilities(&adapter)
            .formats
            .into_iter()
            .find(wgpu::TextureFormat::is_srgb)
            .ok_or_else(|| anyhow!("The surface has no sRGB format."))?;
        let info = adapter.get_info();
        eprintln!(
            "RapidRAW preview: {} ({:?}, {:?}, {} {}), {:?}",
            info.name, info.backend, info.device_type, info.driver, info.driver_info, config.format
        );
        let (device, queue) =
            pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
                required_limits: wgpu::Limits::default().using_resolution(adapter.limits()),
                ..Default::default()
            }))?;
        let monitor = MonitorLut::new(display.0.as_ptr(), &device, &queue);
        let renderer = Renderer::new(&device, config.format, "fragment_main");
        let histogram = Histogram::new(&device);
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
            renderer,
            picture,
            monitor,
            histogram,
            configured: false,
            trace: std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some(),
            _display: display,
            _instance: instance,
        })
    }

    fn upload(
        &mut self,
        width: u32,
        height: u32,
        rgba: &[u8],
        color: Option<SourceColor>,
    ) -> Result<()> {
        let start = Instant::now();
        let format = if color.is_some() {
            wgpu::TextureFormat::Rgba16Float
        } else {
            wgpu::TextureFormat::Rgba8UnormSrgb
        };
        let picture = self.renderer.picture(
            &self.device,
            width,
            height,
            format,
            color,
            Some(&self.monitor.view),
        )?;
        picture.upload(&self.queue, rgba);
        self.picture = picture;
        if self.trace {
            eprintln!(
                "Uploaded {width}x{height} {:?} source in {:.0} ms",
                format,
                start.elapsed().as_secs_f64() * 1000.0
            );
        }
        Ok(())
    }

    fn draw(
        &mut self,
        extents: [u32; 2],
        surface_size: [u32; 2],
        edit: Edit,
        mut viewing: Viewing,
        mode: u32,
    ) -> Result<()> {
        let start = Instant::now();
        let [width, height] = extents;
        let [surface_width, surface_height] = surface_size;
        if !self.configured
            || self.config.width != surface_width
            || self.config.height != surface_height
        {
            self.config.width = surface_width;
            self.config.height = surface_height;
            self.surface.configure(&self.device, &self.config);
            self.configured = true;
            if self.trace {
                eprintln!("Vulkan surface configured {surface_width}x{surface_height}");
            }
        }
        let mut frame = self.surface.get_current_texture();
        if matches!(
            frame,
            CurrentSurfaceTexture::Outdated | CurrentSurfaceTexture::Lost
        ) {
            self.surface.configure(&self.device, &self.config);
            frame = self.surface.get_current_texture();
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
        self.renderer
            .update(&self.queue, extents, &self.picture, edit, viewing, mode);
        let view = frame.texture.create_view(&Default::default());
        let mut commands = self.device.create_command_encoder(&Default::default());
        self.renderer
            .render(&mut commands, &view, &self.picture, Some(extents));
        self.queue.submit([commands.finish()]);
        frame.present();
        if self.trace {
            let source = match mode {
                3 => "developed_preview",
                4 => "jpeg_companion",
                5 => "camera_reference",
                _ => "preview",
            };
            eprintln!(
                "{source}: presented {width}x{height} at {:+.2} EV mode={mode}, grid={}, zoom={}, {:.2} ms on render thread",
                edit.exposure,
                viewing.guides,
                viewing.zoom,
                start.elapsed().as_secs_f64() * 1000.0
            );
        }
        Ok(())
    }
}

#[unsafe(no_mangle)]
extern "C" fn preview_create(window: c_ulong, clip_window: c_ulong) -> *mut Preview {
    ffi_result(ptr::null_mut(), || {
        Ok(Box::into_raw(Box::new(Preview::new(window, clip_window)?)))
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
        unsafe { &mut *preview }.upload(width as u32, height as u32, rgba, None)?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload_raw(preview: *mut Preview, raw: *const RawFrame) -> c_int {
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
        )?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_draw_v2(
    preview: *mut Preview,
    width: c_int,
    height: c_int,
    surface_width: c_int,
    surface_height: c_int,
    settings: *const [f32; Edit::LENGTH],
    edit_length: usize,
    view: *const [f32; 7],
    mode: c_int,
    view_flags: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !preview.is_null()
                && width > 0
                && height > 0
                && surface_width >= width
                && surface_height >= height
                && !settings.is_null() && edit_length == Edit::LENGTH
                && !view.is_null()
                && (0..=5).contains(&mode),
            "Invalid viewport parameters."
        );
        let edit = Edit::from_values(unsafe { *settings })?;
        let values = unsafe { *view };
        ensure!(
            values.iter().all(|value| value.is_finite()),
            "Viewport values must be finite."
        );
        let [zoom, x, y, left, top, right, bottom] = values;
        let viewing = Viewing {
            zoom,
            pan: [x, y],
            draft: [left, top, right, bottom],
            guides: view_flags & 1 != 0,
            clipping: view_flags & 2 != 0,
            ..Default::default()
        };
        unsafe { &mut *preview }.draw(
            [width as u32, height as u32],
            [surface_width as u32, surface_height as u32],
            edit,
            viewing,
            mode as u32,
        )?;
        Ok(0)
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_start_histogram_v2(
    preview: *mut Preview,
    settings: *const [f32; Edit::LENGTH],
    edit_length: usize,
    mode: c_int,
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !preview.is_null() && !settings.is_null() && edit_length == Edit::LENGTH && (2..=5).contains(&mode),
            "Invalid histogram request."
        );
        let preview = unsafe { &mut *preview };
        let edit = Edit::from_values(unsafe { *settings })?;
        preview.renderer.update(
            &preview.queue,
            [1, 1],
            &preview.picture,
            edit,
            Viewing::default(),
            mode as u32,
        );
        preview.histogram.start(
            &preview.device,
            &preview.queue,
            &preview.renderer,
            &preview.picture,
        )?;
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
        Ok(i32::from(
            preview
                .histogram
                .poll(&preview.device, unsafe { &mut *destination })?,
        ))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_destroy(preview: *mut Preview) {
    // The render worker closes the Vulkan surface before AWT disposes of the Canvas.
    let _ = ffi_result(1, || {
        drop(unsafe { Box::from_raw(preview) });
        Ok(0)
    });
}
