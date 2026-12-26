use std::sync::mpsc::{self, Receiver, TryRecvError};

use anyhow::{Context, Result, anyhow, ensure};

use crate::{
    export::fit_longest_edge,
    recipe::Edit,
    renderer::{Picture, Renderer, photo_shader},
    scope_analysis::{ScopeAnalysis, ScopeFrame, analyze_waveform},
};

const MAX_EDGE: u32 = 256;
const SAMPLE_BYTES: u64 = 8;

pub(crate) fn sample_size(edit: Edit, width: u32, height: u32) -> [u32; 2] {
    let (width, height) = edit.output_size(width, height);
    let (width, height) = fit_longest_edge(width, height, MAX_EDGE);
    [width, height]
}

pub(crate) struct ScopeSampler {
    pipeline: wgpu::ComputePipeline,
    samples: wgpu::Buffer,
    readback: wgpu::Buffer,
    output: wgpu::BindGroup,
    pending: Option<PendingRead>,
}

struct PendingRead {
    result: Receiver<Result<(), wgpu::BufferAsyncError>>,
    size: [u32; 2],
}

pub(crate) struct ScopeSamples {
    size: [u32; 2],
    pixels: Vec<[u32; 2]>,
}

pub(crate) struct ScopeMeasurement {
    pub analysis: ScopeAnalysis,
    pub valid_pixels: usize,
    pub effective_coverage: f64,
}

impl ScopeSampler {
    pub fn new(device: &wgpu::Device) -> Self {
        let shader = photo_shader(device);
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Edited photo scope sampling"),
            layout: None,
            module: &shader,
            entry_point: Some("scope_main"),
            compilation_options: Default::default(),
            cache: None,
        });
        let buffer = |label, usage| {
            device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: Self::byte_len([MAX_EDGE, MAX_EDGE]),
                usage,
                mapped_at_creation: false,
            })
        };
        let samples = buffer(
            "Scope samples",
            wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
        );
        let readback = buffer(
            "Scope readback",
            wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
        );
        let output = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("Scope sample output"),
            layout: &pipeline.get_bind_group_layout(2),
            entries: &[wgpu::BindGroupEntry {
                binding: 1,
                resource: samples.as_entire_binding(),
            }],
        });
        Self {
            pipeline,
            samples,
            readback,
            output,
            pending: None,
        }
    }

    pub fn byte_len([width, height]: [u32; 2]) -> u64 {
        u64::from(width) * u64::from(height) * SAMPLE_BYTES
    }

    pub fn start(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        renderer: &Renderer,
        picture: &Picture,
        original: bool,
        size: [u32; 2],
    ) -> Result<wgpu::SubmissionIndex> {
        ensure!(
            self.pending.is_none(),
            "A scope readback is already running."
        );
        ensure!(
            size.iter().all(|edge| (1..=MAX_EDGE).contains(edge)),
            "Invalid scope dimensions."
        );
        let target = renderer.source_group(
            device,
            &self.pipeline.get_bind_group_layout(0),
            picture.sampled_view(original),
            picture.range_view(original),
            None,
        );
        let masks = renderer.histogram_lut_group(&self.pipeline.get_bind_group_layout(1));
        let mut commands = device.create_command_encoder(&Default::default());
        {
            let mut pass = commands.begin_compute_pass(&Default::default());
            pass.set_pipeline(&self.pipeline);
            pass.set_bind_group(0, &target, &[]);
            pass.set_bind_group(1, &masks, &[]);
            pass.set_bind_group(2, &self.output, &[]);
            pass.dispatch_workgroups(size[0].div_ceil(8), size[1].div_ceil(8), 1);
        }
        let bytes = Self::byte_len(size);
        commands.copy_buffer_to_buffer(&self.samples, 0, &self.readback, 0, bytes);
        let submission = queue.submit([commands.finish()]).context("Failed to submit scope commands.")?;
        let (send, result) = mpsc::channel();
        self.readback
            .slice(..bytes)
            .map_async(wgpu::MapMode::Read, move |status| {
                let _ = send.send(status);
            });
        self.pending = Some(PendingRead { result, size });
        Ok(submission)
    }

    pub fn poll(&mut self, device: &wgpu::Device) -> Result<Option<ScopeSamples>> {
        let Some(pending) = self.pending.as_ref() else {
            return Ok(None);
        };
        device.poll(wgpu::PollType::Poll)?;
        let status = match pending.result.try_recv() {
            Err(TryRecvError::Empty) => return Ok(None),
            result => result,
        };
        let size = pending.size;
        self.pending = None;
        status.context("Scope readback was disconnected.")??;
        let pixels = {
            let view = self
                .readback
                .slice(..Self::byte_len(size))
                .get_mapped_range()?;
            bytemuck::cast_slice(&view).to_vec()
        };
        self.readback.unmap();
        Ok(Some(ScopeSamples { size, pixels }))
    }
}

impl ScopeSamples {
    pub fn analyze(self, channel: Option<&str>) -> Result<ScopeMeasurement> {
        let [width, height] = self.size;
        let mut rgba = Vec::with_capacity(self.pixels.len() * 4);
        let mut weights = Vec::with_capacity(self.pixels.len());
        let mut valid_pixels = 0;
        let mut total_weight = 0_u64;
        for [packed, coverage] in self.pixels {
            let pixel = packed.to_le_bytes();
            let valid = pixel[3] > 0;
            valid_pixels += usize::from(valid);
            rgba.extend(pixel);
            let weight = if valid { coverage as u16 } else { 0 };
            weights.push(weight);
            total_weight += u64::from(weight);
        }
        let analysis = analyze_waveform(
            &ScopeFrame {
                rgba: &rgba,
                width,
                height,
                row_stride: width as usize * 4,
                peak: 1.0,
                weights: Some(&weights),
            },
            channel,
        )
        .map_err(|error| anyhow!(error))?;
        Ok(ScopeMeasurement {
            analysis,
            valid_pixels,
            effective_coverage: total_weight as f64 / f64::from(u16::MAX),
        })
    }
}
