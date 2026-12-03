use rayon::prelude::*;
use wgpu::util::DeviceExt;

use super::{storage, whole};

const SHADER: &str = concat!(
    include_str!("../../shaders/lens_warp.wgsl"),
    "\n",
    include_str!("lens_tca.wgsl"),
);
const TILE: u32 = 16;

#[derive(Clone, Copy)]
pub(crate) struct LensTca {
    red: [f32; 3],
    blue: [f32; 3],
    radial_scale: f64,
}

#[repr(C)]
#[derive(Clone, Copy, bytemuck::Pod, bytemuck::Zeroable)]
struct Parameters {
    size: [u32; 2],
    center: [f32; 2],
    red: [f32; 4],
    blue: [f32; 4],
}

impl LensTca {
    pub(crate) fn new([r, b, cr, cb, br, bb]: [f64; 6], radial_scale: f64) -> Self {
        Self {
            red: [r, cr, br].map(|v| v as f32),
            blue: [b, cb, bb].map(|v| v as f32),
            radial_scale,
        }
    }

    fn parameters(self, width: u32, height: u32) -> Parameters {
        let half_diagonal = f64::from(width).hypot(f64::from(height)) * 0.5;
        Parameters {
            size: [width, height],
            center: [(width - 1) as f32 * 0.5, (height - 1) as f32 * 0.5],
            red: [
                self.red[0],
                self.red[1],
                self.red[2],
                (self.radial_scale / half_diagonal) as f32,
            ],
            blue: [self.blue[0], self.blue[1], self.blue[2], 0.0],
        }
    }

    pub(crate) fn apply_cpu(self, source: &[[f32; 3]], width: u32, height: u32) -> Vec<[f32; 3]> {
        let parameters = self.parameters(width, height);
        let sample = |x: f32, y: f32, channel: usize| {
            let x = x.clamp(0.0, (width - 1) as f32);
            let y = y.clamp(0.0, (height - 1) as f32);
            let (left, top) = (x as u32, y as u32);
            let right = (left + 1).min(width - 1);
            let bottom = (top + 1).min(height - 1);
            let at = |x, y| source[(y * width + x) as usize][channel];
            let mix = |a: f32, b: f32, t: f32| a + (b - a) * t;
            let fx = x - left as f32;
            mix(
                mix(at(left, top), at(right, top), fx),
                mix(at(left, bottom), at(right, bottom), fx),
                y - top as f32,
            )
        };
        source
            .par_iter()
            .enumerate()
            .map(|(i, pixel)| {
                let x = (i % width as usize) as f32;
                let y = (i / width as usize) as f32;
                let [cx, cy] = parameters.center;
                let (dx, dy) = (x - cx, y - cy);
                let radius = (dx * dx + dy * dy).sqrt() * parameters.red[3];
                let channel = |[v, c, b, _]: [f32; 4], index| {
                    let delta = v + radius * (c + radius * b) - 1.0;
                    sample(x + dx * delta, y + dy * delta, index)
                };
                [
                    channel(parameters.red, 0),
                    pixel[1],
                    channel(parameters.blue, 2),
                ]
            })
            .collect()
    }

    pub(super) fn pipeline(device: &wgpu::Device) -> wgpu::ComputePipeline {
        let module = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Camera RGB Lensfun CA"),
            source: wgpu::ShaderSource::Wgsl(SHADER.into()),
        });
        device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Camera RGB Lensfun CA"),
            layout: None,
            module: &module,
            entry_point: Some("correct_lens_tca"),
            compilation_options: Default::default(),
            cache: None,
        })
    }

    pub(super) fn encode(
        self,
        device: &wgpu::Device,
        encoder: &mut wgpu::CommandEncoder,
        pipeline: &wgpu::ComputePipeline,
        source: &wgpu::Buffer,
        width: u32,
        height: u32,
    ) -> wgpu::Buffer {
        let output = storage(
            device,
            "Lensfun-corrected camera RGB",
            source.size(),
            wgpu::BufferUsages::STORAGE,
        );
        let uniform = device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("Camera RGB Lensfun parameters"),
            contents: bytemuck::bytes_of(&self.parameters(width, height)),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bindings = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("Camera RGB Lensfun bindings"),
            layout: &pipeline.get_bind_group_layout(0),
            entries: &[whole(0, &uniform), whole(1, source), whole(2, &output)],
        });
        let mut pass = encoder.begin_compute_pass(&Default::default());
        pass.set_pipeline(pipeline);
        pass.set_bind_group(0, &bindings, &[]);
        pass.dispatch_workgroups(width.div_ceil(TILE), height.div_ceil(TILE), 1);
        output
    }
}
