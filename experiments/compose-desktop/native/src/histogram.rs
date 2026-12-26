use std::sync::mpsc::{self, Receiver, TryRecvError};

use anyhow::{Context, Result, ensure};

use crate::renderer::{Picture, Renderer, photo_shader};

pub(crate) const BINS: usize = 128;
pub(crate) const WORDS: usize = 3 * BINS + 3;
const BYTES: u64 = (WORDS * size_of::<u32>()) as u64;
// The shader samples a 128 by 128 grid in 8 by 8 workgroups.
const GROUPS: u32 = 16;

pub(crate) struct Histogram {
    pipeline: wgpu::ComputePipeline,
    counts: wgpu::Buffer,
    output: wgpu::BindGroup,
    readback: wgpu::Buffer,
    completion: Option<Receiver<Result<(), wgpu::BufferAsyncError>>>,
}

impl Histogram {
    pub fn new(device: &wgpu::Device) -> Self {
        let shader = photo_shader(device);
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Edited photo histogram"),
            layout: None,
            module: &shader,
            entry_point: Some("histogram_main"),
            compilation_options: Default::default(),
            cache: None,
        });
        let counts = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("GPU histogram bins"),
            size: BYTES,
            usage: wgpu::BufferUsages::STORAGE
                | wgpu::BufferUsages::COPY_DST
                | wgpu::BufferUsages::COPY_SRC,
            mapped_at_creation: false,
        });
        let output = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("Histogram counts"),
            layout: &pipeline.get_bind_group_layout(2),
            entries: &[wgpu::BindGroupEntry {
                binding: 0,
                resource: counts.as_entire_binding(),
            }],
        });
        let readback = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("Histogram counters readback"),
            size: BYTES,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        Self {
            pipeline,
            counts,
            output,
            readback,
            completion: None,
        }
    }

    pub fn start(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        renderer: &Renderer,
        picture: &Picture,
        original: bool,
    ) -> Result<()> {
        ensure!(
            self.completion.is_none(),
            "A histogram request is already running."
        );
        let source = renderer.source_group(
            device,
            &self.pipeline.get_bind_group_layout(0),
            picture.sampled_view(original),
            picture.range_view(original),
            None,
        );
        let lut = renderer.histogram_lut_group(&self.pipeline.get_bind_group_layout(1));
        let mut commands = device.create_command_encoder(&Default::default());
        commands.clear_buffer(&self.counts, 0, None);
        {
            let mut pass = commands.begin_compute_pass(&Default::default());
            pass.set_pipeline(&self.pipeline);
            pass.set_bind_group(0, &source, &[]);
            pass.set_bind_group(1, &lut, &[]);
            pass.set_bind_group(2, &self.output, &[]);
            pass.dispatch_workgroups(GROUPS, GROUPS, 1);
        }
        commands.copy_buffer_to_buffer(&self.counts, 0, &self.readback, 0, BYTES);
        queue.submit([commands.finish()]).context("Failed to submit histogram commands.")?;
        let (send, receive) = mpsc::channel();
        self.readback
            .slice(..)
            .map_async(wgpu::MapMode::Read, move |result| {
                let _ = send.send(result);
            });
        self.completion = Some(receive);
        Ok(())
    }

    pub fn poll(&mut self, device: &wgpu::Device, out: &mut [u32; WORDS]) -> Result<bool> {
        let Some(completion) = &self.completion else {
            return Ok(false);
        };
        device.poll(wgpu::PollType::Poll)?;
        let result = match completion.try_recv() {
            Err(TryRecvError::Empty) => return Ok(false),
            result => result,
        };
        self.completion = None;
        result.context("Histogram completion was disconnected.")??;
        {
            let view = self.readback.slice(..).get_mapped_range()?;
            out.copy_from_slice(bytemuck::cast_slice(&view));
        }
        self.readback.unmap();
        Ok(true)
    }
}
