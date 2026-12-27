use std::ffi::{c_char, c_int};
use std::path::Path;
use std::sync::mpsc;
use std::time::Duration;

use anyhow::{Context, Result, ensure};
use half::f16;
use rayon::prelude::*;

use crate::export::{fit_longest_edge, load_raster_source};
use crate::export_metadata::is_cr3;
use crate::healing::{HealingStroke, PreparedHealing};
use crate::lut::{SharedLuts, clone_luts};
use crate::raw::{RawFrame, RawOptions, develop_file, ffi_result, ffi_string};
use crate::recipe::Edit;
use crate::renderer::{Picture, Renderer, SourceColor, Viewing, vulkan_instance};

const THUMBNAIL_EDGE: u32 = 320;
const SOURCE_EDGE: u32 = 1280;
const TARGET_FORMAT: wgpu::TextureFormat = wgpu::TextureFormat::Rgba8UnormSrgb;

fn reduce_pixels(
    width: u32,
    height: u32,
    w: u32,
    h: u32,
    pixel: impl Fn(usize) -> [f32; 4] + Sync,
) -> Vec<[f16; 4]> {
    let coordinate = |value: u32, original: u32, reduced: u32| {
        (u64::from(value) * u64::from(original) / u64::from(reduced)) as u32
    };
    (0..w * h)
        .into_par_iter()
        .map(|index| {
            let (x, y) = (index % w, index / w);
            let left = coordinate(x, width, w);
            let right = coordinate(x + 1, width, w);
            let top = coordinate(y, height, h);
            let bottom = coordinate(y + 1, height, h);
            let mut sum = [0.0; 4];
            for y in top..bottom {
                for x in left..right {
                    let [r, g, b, a] = pixel(y as usize * width as usize + x as usize);
                    sum[0] += r * a;
                    sum[1] += g * a;
                    sum[2] += b * a;
                    sum[3] += a;
                }
            }
            let opacity = sum[3];
            if opacity == 0.0 {
                return [f16::ZERO; 4];
            }
            [
                f16::from_f32(sum[0] / opacity),
                f16::from_f32(sum[1] / opacity),
                f16::from_f32(sum[2] / opacity),
                f16::from_f32(opacity / ((right - left) as f32 * (bottom - top) as f32)),
            ]
        })
        .collect()
}

#[unsafe(no_mangle)]
extern "C" fn raw_overview(frame: &RawFrame) -> *mut RawFrame {
    ffi_result(std::ptr::null_mut(), || {
        let step = frame.width.max(frame.height).div_ceil(2048);
        ensure!(step > 1, "The RAW already fits the overview.");
        let width = frame.width.div_ceil(step);
        let height = frame.height.div_ceil(step);
        let rgba = reduce_pixels(frame.width, frame.height, width, height, |index| {
            frame.rgba[index].map(f16::to_f32)
        });
        Ok(Box::into_raw(Box::new(RawFrame {
            width,
            height,
            rgba,
            color: frame.color,
            lens: frame.lens.clone(),
        })))
    })
}

struct ThumbnailSource {
    key: String,
    options: RawOptions,
    original_size: [u32; 2],
    picture: Picture,
    pixels: Vec<[f16; 4]>,
    healing: Vec<HealingStroke>,
}

pub(crate) struct ThumbnailRenderer {
    source_edge: u32,
    decoding: rayon::ThreadPool,
    device: wgpu::Device,
    queue: wgpu::Queue,
    renderer: Renderer,
    luts: Option<SharedLuts>,
    source: Option<ThumbnailSource>,
}

impl ThumbnailRenderer {
    pub(crate) fn new(luts: Option<SharedLuts>) -> Result<Self> {
        Self::with_decode_threads(luts, 2)
    }

    pub(crate) fn for_series(edge: u32) -> Result<Self> {
        Ok(Self {
            source_edge: edge,
            ..Self::new(None)?
        })
    }

    pub(crate) fn for_semantic_index() -> Result<Self> {
        let threads = std::thread::available_parallelism()
            .map_or(2, |cores| cores.get().div_ceil(4).min(8));
        Self::with_decode_threads(None, threads)
    }

    fn with_decode_threads(luts: Option<SharedLuts>, threads: usize) -> Result<Self> {
        let adapter = pollster::block_on(vulkan_instance().request_adapter(
            &wgpu::RequestAdapterOptions {
                power_preference: wgpu::PowerPreference::HighPerformance,
                ..Default::default()
            },
        ))?;
        let (device, queue) = pollster::block_on(adapter.request_device(&Default::default()))?;
        let renderer = Renderer::new(&device, TARGET_FORMAT, "export_main", luts.clone());
        let decoding = rayon::ThreadPoolBuilder::new().num_threads(threads).build()?;
        Ok(Self {
            source_edge: SOURCE_EDGE,
            decoding,
            device,
            queue,
            renderer,
            luts,
            source: None,
        })
    }

    fn load(&mut self, path: &Path, key: &str, frame: Option<&RawFrame>, options: RawOptions) -> Result<()> {
        if self.source.as_ref().is_some_and(|source| source.key == key && source.options == options) {
            return Ok(());
        }
        if let Some(raw) = frame.filter(|raw| {
            let early = options.lens_ca && raw.color.lens.is_some_and(|lens| lens.tca.is_some());
            raw.color.lens_tca_applied == early
        }) {
            return self.prepare_source(key, options, raw.width, raw.height, Some(raw.color), |index| {
                raw.rgba[index].map(f16::to_f32)
            });
        }
        if is_cr3(path) {
            let (decoded, color, _) = self.decoding.install(|| develop_file(path, None, options))?;
            return self.prepare_source(
                key,
                options,
                decoded.width(),
                decoded.height(),
                Some(color),
                |index| {
                    let index = index * 3;
                    let data = decoded.as_raw();
                    [data[index], data[index + 1], data[index + 2], 1.0]
                },
            );
        }
        let raster = self.decoding.install(|| load_raster_source(path))?;
        self.prepare_source(key, options, raster.width, raster.height, None, |index| {
            raster.rgba[index]
        })
    }

    fn prepare_source(
        &mut self,
        key: &str,
        options: RawOptions,
        width: u32,
        height: u32,
        color: Option<SourceColor>,
        pixel: impl Fn(usize) -> [f32; 4] + Sync,
    ) -> Result<()> {
        ensure!(width > 0 && height > 0, "The thumbnail source is empty.");
        let (w, h) = fit_longest_edge(width, height, self.source_edge);
        let rgba = self
            .decoding
            .install(|| reduce_pixels(width, height, w, h, &pixel));
        let mut picture = self.renderer.picture(
            &self.device,
            w,
            h,
            wgpu::TextureFormat::Rgba16Float,
            color,
            None,
        )?;
        picture.upload(&self.queue, bytemuck::cast_slice(&rgba), None);
        self.source = Some(ThumbnailSource {
            key: key.to_owned(),
            options,
            original_size: [width, height],
            picture,
            pixels: rgba,
            healing: Vec::new(),
        });
        Ok(())
    }

    fn apply_healing(&mut self, strokes: Vec<HealingStroke>) -> Result<()> {
        let source = self
            .source
            .as_mut()
            .context("The thumbnail source is missing.")?;
        if source.healing == strokes {
            return Ok(());
        }
        let w = source.picture.extent.width;
        let h = source.picture.extent.height;
        let patch = self.decoding.install(|| {
            PreparedHealing::new(
                [w, h],
                source.original_size,
                wgpu::TextureFormat::Rgba16Float,
                &strokes,
                |x, y| source.pixels[(y * w + x) as usize].map(f16::to_f32),
                |color| color.map(f16::from_f32),
            )
        })?;
        self.renderer.apply_healing(
            &self.device,
            &self.queue,
            &mut source.picture,
            Some(&patch),
            None,
        )?;
        source.healing = strokes;
        Ok(())
    }

    fn render(&self, edit: Edit, pixels: &mut [u8]) -> Result<[u32; 2]> {
        self.render_at_size(edit, THUMBNAIL_EDGE, pixels)
    }

    pub(crate) fn semantic_base(&mut self, path: &Path) -> Result<image::RgbImage> {
        self.inference_base(path, None)
    }

    pub(crate) fn inference_base(&mut self, path: &Path, frame: Option<&RawFrame>) -> Result<image::RgbImage> {
        self.source = None;
        let result = (|| {
            self.load(path, "", frame, RawOptions::default())?;
            let mut rgba = vec![0; (self.source_edge * self.source_edge * 4) as usize];
            let [width, height] =
                self.render_at_size(Edit::default(), self.source_edge, &mut rgba)?;
            let pixels = rgba[..(width * height * 4) as usize]
                .chunks_exact(4)
                .flat_map(|pixel| [pixel[0], pixel[1], pixel[2]])
                .collect();
            image::RgbImage::from_raw(width, height, pixels).context("Invalid photo preview for inference.")
        })();
        self.source = None;
        result
    }

    fn render_at_size(&self, edit: Edit, edge: u32, pixels: &mut [u8]) -> Result<[u32; 2]> {
        let source = self
            .source
            .as_ref()
            .context("The thumbnail source is missing.")?;
        let [source_width, source_height] = source.original_size;
        let (width, height) = edit.output_size(source_width, source_height);
        let (width, height) = fit_longest_edge(width, height, edge);
        let row = width * 4;
        let padded = row.next_multiple_of(wgpu::COPY_BYTES_PER_ROW_ALIGNMENT);
        ensure!(
            pixels.len() >= row as usize * height as usize,
            "The thumbnail buffer is too small."
        );
        self.renderer.update(
            &self.queue,
            [width, height],
            &source.picture,
            edit,
            Viewing::default(),
            if source.picture.color.is_some() { 3 } else { 2 },
        );
        let extent = wgpu::Extent3d {
            width,
            height,
            depth_or_array_layers: 1,
        };
        let target = self.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("Edited thumbnail"),
            size: extent,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: TARGET_FORMAT,
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
            texture_binding_view_dimension: None,
        });
        let readback = self.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Edited thumbnail readback"),
            size: u64::from(padded) * u64::from(height),
            usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
            mapped_at_creation: false,
        });
        let mut commands = self.device.create_command_encoder(&Default::default());
        self.renderer.render(
            &mut commands,
            &target.create_view(&Default::default()),
            &source.picture,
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
        let submission = self.queue.submit([commands.finish()]).context("Failed to submit thumbnail commands.")?;
        let (send, receive) = mpsc::channel();
        readback
            .slice(..)
            .map_async(wgpu::MapMode::Read, move |result| {
                let _ = send.send(result);
            });
        self.device.poll(wgpu::PollType::Wait {
            submission_index: Some(submission),
            timeout: Some(Duration::from_secs(4)),
        })?;
        receive
            .recv_timeout(Duration::from_secs(1))
            .context("Could not read the edited thumbnail.")??;
        {
            let mapped = readback.slice(..).get_mapped_range()?;
            for (out, input) in pixels
                .chunks_exact_mut(row as usize)
                .zip(mapped.chunks_exact(padded as usize))
            {
                out.copy_from_slice(&input[..row as usize]);
            }
        }
        readback.unmap();
        Ok([width, height])
    }
}

#[unsafe(no_mangle)]
extern "C" fn thumbnail_renderer_create() -> *mut ThumbnailRenderer {
    unsafe { thumbnail_renderer_create_v2(std::ptr::null()) }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn thumbnail_renderer_create_v2(luts: *const SharedLuts) -> *mut ThumbnailRenderer {
    let luts = unsafe { clone_luts(luts) };
    ffi_result(std::ptr::null_mut(), || {
        Ok(Box::into_raw(Box::new(ThumbnailRenderer::new(luts)?)))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn thumbnail_renderer_destroy(renderer: *mut ThumbnailRenderer) {
    if !renderer.is_null() {
        drop(unsafe { Box::from_raw(renderer) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn thumbnail_renderer_render(
    renderer: *mut ThumbnailRenderer,
    path: *const c_char,
    source_key: *const c_char,
    frame: *const RawFrame,
    edit: *const f32,
    edit_len: usize,
    pixels: *mut u8,
    pixel_len: usize,
    dimensions: *mut [u32; 2],
) -> c_int {
    unsafe {
        thumbnail_renderer_render_v2(
            renderer,
            path,
            source_key,
            frame,
            edit,
            edit_len,
            std::ptr::null(),
            pixels,
            pixel_len,
            dimensions,
        )
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn thumbnail_renderer_render_v2(
    renderer: *mut ThumbnailRenderer,
    path: *const c_char,
    source_key: *const c_char,
    frame: *const RawFrame,
    edit: *const f32,
    edit_len: usize,
    healing: *const c_char,
    pixels: *mut u8,
    pixel_len: usize,
    dimensions: *mut [u32; 2],
) -> c_int {
    ffi_result(1, || {
        ensure!(
            !renderer.is_null()
                && !edit.is_null()
                && Edit::accepts_length(edit_len)
                && !pixels.is_null()
                && !dimensions.is_null()
                && pixel_len == (THUMBNAIL_EDGE * THUMBNAIL_EDGE * 4) as usize,
            "Invalid thumbnail buffers."
        );
        let renderer = unsafe { &mut *renderer };
        let path = Path::new(unsafe { ffi_string(path)? });
        let key = unsafe { ffi_string(source_key)? };
        let edit = unsafe { Edit::read_wire(edit, edit_len)? };
        let _ready_lut = edit.lut.prepare(renderer.luts.as_ref())?;
        renderer.load(path, key, unsafe { frame.as_ref() }, edit.raw_options())?;
        let work = if healing.is_null() {
            crate::masks::LocalWork::default()
        } else {
            crate::masks::parse_work(unsafe { ffi_string(healing)? })?
        };
        renderer.apply_healing(work.healing)?;
        let source = renderer.source.as_ref().context("The thumbnail source is missing.")?;
        renderer.renderer.set_local_masks(&renderer.queue, &source.picture, work.masks, None)?;
        let size = renderer.render(edit, unsafe {
            std::slice::from_raw_parts_mut(pixels, pixel_len)
        })?;
        unsafe {
            *dimensions = size;
        }
        if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
            eprintln!("edited_thumbnail: {}x{}", size[0], size[1]);
        }
        Ok(0)
    })
}
