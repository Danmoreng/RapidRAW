use std::{
    path::Path,
    sync::{atomic::Ordering, mpsc},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, anyhow, ensure};

use crate::{
    export::{ExportSource, fit_longest_edge, load_source},
    lut::SharedLuts,
    masks::LocalWork,
    raw::DecodeRequest,
    recipe::Edit,
    renderer::{Renderer, Viewing, photo_shader, vulkan_instance},
    scope_analysis::{ScopeAnalysis, ScopeFrame, analyze_waveform},
};

const MAX_EDGE: u32 = 256;

pub(crate) struct ScopeCapture {
    pub analysis: ScopeAnalysis,
    pub adapter: wgpu::AdapterInfo,
    pub source_size: [u32; 2],
    pub decoded_raw: bool,
    pub sample_size: [u32; 2],
    pub readback_bytes: u64,
    pub valid_pixels: usize,
    pub effective_coverage: f64,
    pub gpu_readback_ms: f64,
    pub cpu_scopes_ms: f64,
}

pub(crate) struct Request<'a> {
    pub edit: Edit,
    pub work: LocalWork,
    pub mask_index: Option<usize>,
    pub channel: Option<&'a str>,
    pub luts: Option<SharedLuts>,
    pub generation: Option<(DecodeRequest, usize)>,
}

fn check_generation(generation: Option<&(DecodeRequest, usize)>) -> Result<()> {
    ensure!(
        generation.is_none_or(|(request, sequence)| request.load(Ordering::Acquire) == *sequence),
        "Scope request superseded."
    );
    Ok(())
}

pub(crate) fn capture_path(path: &Path, request: Request<'_>) -> Result<ScopeCapture> {
    check_generation(request.generation.as_ref())?;
    let source = load_source(path, request.generation.clone())?;
    capture(source, request)
}

fn capture(mut source: ExportSource, request: Request<'_>) -> Result<ScopeCapture> {
    let Request {
        edit,
        work,
        mask_index,
        channel,
        luts,
        generation,
    } = request;
    let current = || check_generation(generation.as_ref());
    current()?;
    ensure!(
        mask_index.is_none_or(|i| i < work.masks.len()),
        "Unknown mask index."
    );
    let _ready_lut = edit.lut.prepare(luts.as_ref())?;
    edit.bm3d
        .apply(&mut source, false, current, |_| {}, || {})?;
    crate::healing::apply_healing(
        &mut source.rgba,
        source.width,
        source.height,
        &work.healing,
        current,
    )?;
    let source_size = [source.width, source.height];
    let (width, height) = edit.output_size(source.width, source.height);
    let (width, height) = fit_longest_edge(width, height, MAX_EDGE);
    let readback_bytes = u64::from(width) * u64::from(height) * 8;
    let instance = vulkan_instance();
    let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
        power_preference: wgpu::PowerPreference::HighPerformance,
        ..Default::default()
    }))?;
    let limits = wgpu::Limits::default().using_resolution(adapter.limits());
    let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
        required_features: wgpu::Features::FLOAT32_FILTERABLE,
        required_limits: limits,
        ..Default::default()
    }))?;
    let renderer = Renderer::new(
        &device,
        wgpu::TextureFormat::Rgba32Float,
        "export_main",
        luts,
    );
    let color = source.raw;
    let mut picture = renderer.picture(
        &device,
        source.width,
        source.height,
        wgpu::TextureFormat::Rgba32Float,
        color,
        None,
    )?;
    picture.upload(&queue, bytemuck::cast_slice(&source.rgba));
    drop(source);
    renderer.set_local_masks(&queue, &picture, work.masks, mask_index)?;
    renderer.update(
        &queue,
        [width, height],
        &picture,
        edit,
        Viewing::default(),
        if color.is_some() { 3 } else { 2 },
    );
    current()?;
    let shader = photo_shader(&device);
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
            size: readback_bytes,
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
    let source_group = renderer.source_group(
        &device,
        &pipeline.get_bind_group_layout(0),
        &picture.view,
        &picture.view,
        None,
    );
    let masks = renderer.histogram_lut_group(&pipeline.get_bind_group_layout(1));
    let output = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("Scope sample output"),
        layout: &pipeline.get_bind_group_layout(2),
        entries: &[wgpu::BindGroupEntry {
            binding: 1,
            resource: samples.as_entire_binding(),
        }],
    });
    let start = Instant::now();
    let mut commands = device.create_command_encoder(&Default::default());
    {
        let mut pass = commands.begin_compute_pass(&Default::default());
        pass.set_pipeline(&pipeline);
        pass.set_bind_group(0, &source_group, &[]);
        pass.set_bind_group(1, &masks, &[]);
        pass.set_bind_group(2, &output, &[]);
        pass.dispatch_workgroups(width.div_ceil(8), height.div_ceil(8), 1);
    }
    commands.copy_buffer_to_buffer(&samples, 0, &readback, 0, readback_bytes);
    let submission = queue.submit([commands.finish()]);
    let (send, receive) = mpsc::channel();
    let slice = readback.slice(..);
    slice.map_async(wgpu::MapMode::Read, move |result| {
        let _ = send.send(result);
    });
    device.poll(wgpu::PollType::Wait {
        submission_index: Some(submission),
        timeout: Some(Duration::from_secs(15)),
    })?;
    receive
        .recv_timeout(Duration::from_secs(1))
        .context("Scope readback timed out.")??;
    let gpu_readback_ms = start.elapsed().as_secs_f64() * 1000.0;
    current()?;
    let start = Instant::now();
    let mut rgba = Vec::with_capacity((width * height * 4) as usize);
    let mut weights = Vec::with_capacity((width * height) as usize);
    let mut valid_pixels = 0;
    {
        let data = slice.get_mapped_range();
        for sample in bytemuck::cast_slice::<u8, [u32; 2]>(&data) {
            let pixel = sample[0].to_le_bytes();
            let valid = pixel[3] > 0;
            valid_pixels += usize::from(valid);
            rgba.extend(pixel);
            weights.push(if valid { sample[1] as u16 } else { 0 });
        }
    }
    readback.unmap();
    let effective_coverage =
        weights.iter().map(|&w| u64::from(w)).sum::<u64>() as f64 / f64::from(u16::MAX);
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
    current()?;
    Ok(ScopeCapture {
        analysis,
        adapter: adapter.get_info(),
        source_size,
        decoded_raw: color.is_some(),
        sample_size: [width, height],
        readback_bytes,
        valid_pixels,
        effective_coverage,
        gpu_readback_ms,
        cpu_scopes_ms: start.elapsed().as_secs_f64() * 1000.0,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        path::PathBuf,
        sync::{Arc, Barrier, atomic::AtomicUsize},
    };

    #[test]
    #[ignore = "requires two private CR3s and a Vulkan adapter"]
    fn rapid_raw_switch_returns_only_the_current_generation() {
        let read = |key| PathBuf::from(std::env::var_os(key).expect(key));
        let first = read("RAPIDRAW_SCOPE_RAW_FIRST");
        let second = read("RAPIDRAW_SCOPE_RAW_SECOND");
        let request = Arc::new(AtomicUsize::new(0));
        let barrier = Arc::new(Barrier::new(2));
        let options = |request, generation| Request {
            edit: Edit::default(),
            work: LocalWork::default(),
            mask_index: None,
            channel: Some("luma"),
            luts: None,
            generation: Some((request, generation)),
        };
        std::thread::scope(|thread| {
            let entered = Arc::clone(&barrier);
            let generation = Arc::clone(&request);
            let old = thread.spawn(move || {
                entered.wait();
                capture_path(&first, options(generation, 0))
            });
            barrier.wait();
            request.store(1, Ordering::Release);
            let new = capture_path(&second, options(Arc::clone(&request), 1)).unwrap();
            assert!(new.decoded_raw && new.valid_pixels > 0);
            assert!(old.join().unwrap().is_err());
        });
    }
}
