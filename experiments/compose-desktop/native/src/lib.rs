use std::ffi::{c_int, c_ulong, c_void};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr::{self, NonNull};
use std::slice;

use raw_window_handle::{RawDisplayHandle, RawWindowHandle, XlibDisplayHandle, XlibWindowHandle};
use wgpu::CurrentSurfaceTexture;

#[link(name = "X11")]
unsafe extern "C" {
    fn XOpenDisplay(name: *const std::ffi::c_char) -> *mut c_void;
    fn XDefaultScreen(display: *mut c_void) -> c_int;
    fn XCloseDisplay(display: *mut c_void) -> c_int;
}

struct X11Display(NonNull<c_void>);

impl X11Display {
    fn open() -> Result<Self, String> {
        // A null name uses the same DISPLAY variable as the AWT process.
        NonNull::new(unsafe { XOpenDisplay(ptr::null()) })
            .map(Self)
            .ok_or_else(|| "Could not open the X11 display".to_owned())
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
    pipeline: wgpu::RenderPipeline,
    parameters: wgpu::Buffer,
    sampler: wgpu::Sampler,
    picture: Picture,
    configured: bool,
    trace: bool,
    // Drop the surface and GPU resources before closing its X11 connection.
    _display: X11Display,
}

struct Picture {
    texture: wgpu::Texture,
    bindings: wgpu::BindGroup,
}

impl Picture {
    fn new(
        device: &wgpu::Device,
        pipeline: &wgpu::RenderPipeline,
        parameters: &wgpu::Buffer,
        sampler: &wgpu::Sampler,
        width: u32,
        height: u32,
    ) -> Self {
        let texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Photo preview"),
            size: wgpu::Extent3d {
                width,
                height,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba8UnormSrgb,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });
        let view = texture.create_view(&Default::default());
        let bindings = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("Preview parameters and picture"),
            layout: &pipeline.get_bind_group_layout(0),
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: parameters.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::TextureView(&view),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::Sampler(sampler),
                },
            ],
        });
        Self { texture, bindings }
    }
}

impl Preview {
    fn new(window: c_ulong) -> Result<Self, String> {
        let display = X11Display::open()?;
        let screen = unsafe { XDefaultScreen(display.0.as_ptr()) };
        let mut descriptor = wgpu::InstanceDescriptor::new_without_display_handle();
        descriptor.backends = wgpu::Backends::VULKAN;
        let instance = wgpu::Instance::new(descriptor);
        // AWT keeps the Canvas peer alive until preview_destroy. This Preview owns the
        // X connection. Both handles are valid until the surface has been dropped.
        let surface = unsafe {
            instance.create_surface_unsafe(wgpu::SurfaceTargetUnsafe::RawHandle {
                raw_display_handle: Some(RawDisplayHandle::Xlib(XlibDisplayHandle::new(
                    Some(display.0),
                    screen,
                ))),
                raw_window_handle: RawWindowHandle::Xlib(XlibWindowHandle::new(window)),
            })
        }
        .map_err(|error| error.to_string())?;
        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            compatible_surface: Some(&surface),
            power_preference: wgpu::PowerPreference::HighPerformance,
            ..Default::default()
        }))
        .map_err(|error| error.to_string())?;
        let mut config = surface
            .get_default_config(&adapter, 1, 1)
            .ok_or("The Vulkan adapter cannot present to this window")?;
        config.format = surface
            .get_capabilities(&adapter)
            .formats
            .into_iter()
            .find(wgpu::TextureFormat::is_srgb)
            .ok_or("The surface has no sRGB format")?;
        let info = adapter.get_info();
        eprintln!(
            "RapidRAW preview: {} ({:?}, {:?}, {} {}), {:?}",
            info.name, info.backend, info.device_type, info.driver, info.driver_info, config.format,
        );
        let (device, queue) =
            pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor::default()))
                .map_err(|error| error.to_string())?;
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Photo viewport"),
            source: wgpu::ShaderSource::Wgsl(include_str!("preview.wgsl").into()),
        });
        let pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("Photo viewport"),
            layout: None,
            vertex: wgpu::VertexState {
                module: &shader,
                entry_point: Some("vertex_main"),
                buffers: &[],
                compilation_options: Default::default(),
            },
            fragment: Some(wgpu::FragmentState {
                module: &shader,
                entry_point: Some("fragment_main"),
                targets: &[Some(config.format.into())],
                compilation_options: Default::default(),
            }),
            primitive: Default::default(),
            depth_stencil: None,
            multisample: Default::default(),
            multiview_mask: None,
            cache: None,
        });
        let parameters = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Photo viewport parameters"),
            size: 32,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            ..Default::default()
        });
        let picture = Picture::new(&device, &pipeline, &parameters, &sampler, 1, 1);
        Ok(Self {
            surface,
            config,
            device,
            queue,
            pipeline,
            parameters,
            sampler,
            picture,
            configured: false,
            trace: std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some(),
            _display: display,
        })
    }

    fn upload(&mut self, width: u32, height: u32, rgba: &[u8]) {
        let picture = Picture::new(
            &self.device,
            &self.pipeline,
            &self.parameters,
            &self.sampler,
            width,
            height,
        );
        self.queue.write_texture(
            picture.texture.as_image_copy(),
            rgba,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(width * 4),
                rows_per_image: Some(height),
            },
            picture.texture.size(),
        );
        self.picture = picture;
        if self.trace {
            eprintln!("Uploaded {width}x{height} sRGB preview");
        }
    }

    fn draw(
        &mut self,
        width: u32,
        height: u32,
        exposure: f32,
        mode: c_int,
        guides: bool,
    ) -> Result<(), String> {
        if !self.configured || self.config.width != width || self.config.height != height {
            self.config.width = width;
            self.config.height = height;
            self.surface.configure(&self.device, &self.config);
            self.configured = true;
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
            error => return Err(format!("Could not acquire presentation texture: {error:?}")),
        };

        let values = [
            width as f32,
            height as f32,
            self.picture.texture.width() as f32,
            self.picture.texture.height() as f32,
            exposure,
            mode as f32,
            u8::from(guides) as f32,
            0.0,
        ];
        let mut bytes = [0; 32];
        for (chunk, value) in bytes.chunks_exact_mut(4).zip(values) {
            chunk.copy_from_slice(&value.to_ne_bytes());
        }
        self.queue.write_buffer(&self.parameters, 0, &bytes);
        let view = frame.texture.create_view(&Default::default());
        let mut commands = self.device.create_command_encoder(&Default::default());
        {
            let mut pass = commands.begin_render_pass(&wgpu::RenderPassDescriptor {
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    resolve_target: None,
                    depth_slice: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color::BLACK),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                ..Default::default()
            });
            pass.set_pipeline(&self.pipeline);
            pass.set_bind_group(0, &self.picture.bindings, &[]);
            pass.draw(0..3, 0..1);
        }
        self.queue.submit([commands.finish()]);
        frame.present();
        if self.trace {
            eprintln!(
                "Presented {width}x{height} at {exposure:+.2} EV, mode={mode}, grid={guides}"
            );
        }
        Ok(())
    }
}

#[unsafe(no_mangle)]
extern "C" fn preview_create(window: c_ulong) -> *mut Preview {
    match catch_unwind(|| Preview::new(window)) {
        Ok(Ok(preview)) => Box::into_raw(Box::new(preview)),
        Ok(Err(error)) => {
            eprintln!("RapidRAW preview: {error}");
            ptr::null_mut()
        }
        Err(_) => ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_upload(
    preview: *mut Preview,
    width: c_int,
    height: c_int,
    rgba: *const u8,
    length: c_int,
) -> c_int {
    if preview.is_null() || rgba.is_null() || width <= 0 || height <= 0 {
        return 1;
    }
    let expected = i64::from(width) * i64::from(height);
    if expected.checked_mul(4) != Some(i64::from(length)) {
        return 1;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        // The JVM keeps the source array alive for this call, which copies it to the queue.
        let preview = unsafe { &mut *preview };
        let width = width as u32;
        let height = height as u32;
        let maximum = preview.device.limits().max_texture_dimension_2d;
        if width > maximum || height > maximum {
            return 1;
        }
        preview.upload(width, height, unsafe {
            slice::from_raw_parts(rgba, length as usize)
        });
        0
    })) {
        Ok(code) => code,
        Err(_) => 1,
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_draw(
    preview: *mut Preview,
    width: c_int,
    height: c_int,
    exposure: f32,
    mode: c_int,
    guides: c_int,
) -> c_int {
    if preview.is_null()
        || width <= 0
        || height <= 0
        || !exposure.is_finite()
        || !(0..=2).contains(&mode)
    {
        return 1;
    }
    match catch_unwind(AssertUnwindSafe(|| {
        // Kotlin uses the pointer exclusively on the creating render thread.
        unsafe { &mut *preview }.draw(width as u32, height as u32, exposure, mode, guides != 0)
    })) {
        Ok(Ok(())) => 0,
        Ok(Err(error)) => {
            eprintln!("RapidRAW preview: {error}");
            1
        }
        Err(_) => 1,
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn preview_destroy(preview: *mut Preview) {
    // Kotlin relinquishes the handle on the render thread before disposing the Canvas.
    let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(preview) })));
}
