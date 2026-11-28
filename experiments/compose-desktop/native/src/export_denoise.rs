use std::{
    sync::mpsc,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use half::f16;
use image::Rgb32FImage;
use rayon::prelude::*;

use crate::export::ExportSource;

#[allow(dead_code)]
#[path = "../../../../src-tauri/src/ai/bm3d.rs"]
mod bm3d;
#[path = "../../../../src-tauri/src/ai/denoise_post.rs"]
mod post;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum ExportDenoise {
    Off,
    Bm3dCpu,
    Bm3dVulkan,
}

impl ExportDenoise {
    pub fn from_code(code: i32) -> Result<Self> {
        Ok(match code {
            0 => Self::Off,
            1 => Self::Bm3dCpu,
            2 => Self::Bm3dVulkan,
            _ => anyhow::bail!("Invalid export denoise method."),
        })
    }

    pub fn apply(
        self,
        source: &mut ExportSource,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        check_cancel: impl Fn() -> Result<()> + Sync,
    ) -> Result<()> {
        if self == Self::Off {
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
            .context("Invalid BM3D source dimensions.")?;
        let matcher = (self == Self::Bm3dVulkan
            && source.width.min(source.height) > bm3d::BLOCK_SIZE as u32)
            .then(|| VulkanMatcher::new(device, queue, source.width, source.height))
            .transpose()?;
        let mut filtered = bm3d::denoise_with_matcher(
            &original,
            0.15,
            &|_| {},
            |guide, _, _, threshold| {
                matcher
                    .as_ref()
                    .map(|gpu| gpu.find_groups(guide, threshold, &check_cancel))
                    .transpose()
            },
            &check_cancel,
        )?;
        check_cancel()?;
        post::restore_source(&mut filtered, &original);
        let cached: Vec<f16> = filtered
            .as_raw()
            .par_iter()
            .map(|&v| f16::from_f32(v))
            .collect();
        drop(filtered);
        post::blend_into(&mut original, &cached, (1.0, 0.15));
        check_cancel()?;
        source
            .rgba
            .par_iter_mut()
            .zip(original.as_raw().par_chunks_exact(3))
            .for_each(|(pixel, rgb)| pixel[..3].copy_from_slice(rgb));
        if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
            eprintln!(
                "BM3D {} with transfers and detail recovery: {:.3}s",
                if matcher.is_some() { "Vulkan" } else { "CPU" },
                started.elapsed().as_secs_f64()
            );
        }
        Ok(())
    }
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
            let submitted = self.queue.submit([commands.finish()]);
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
                let mapped = slice.get_mapped_range();
                groups.extend_from_slice(bytemuck::cast_slice(&mapped));
            }
            self.readback.unmap();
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
