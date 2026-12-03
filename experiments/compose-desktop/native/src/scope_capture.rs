use std::{
    path::Path,
    sync::atomic::Ordering,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};

use crate::{
    export::{ExportSource, load_source},
    lut::SharedLuts,
    masks::LocalWork,
    raw::DecodeRequest,
    recipe::Edit,
    renderer::{Renderer, Viewing, vulkan_instance},
    scope_analysis::ScopeAnalysis,
    scope_sampler::{ScopeSampler, sample_size},
};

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
    let source = load_source(path, request.generation.clone(), request.edit.uses_lens_ca())?;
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
    let size = sample_size(edit, source.width, source.height);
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
    renderer.set_local_masks(&queue, &picture, work.masks, None)?;
    renderer.update(
        &queue,
        size,
        &picture,
        edit,
        Viewing {
            analysis_mask: mask_index,
            ..Viewing::default()
        },
        if color.is_some() { 3 } else { 2 },
    );
    current()?;
    let mut sampler = ScopeSampler::new(&device);
    let start = Instant::now();
    let submission = sampler.start(&device, &queue, &renderer, &picture, false, size)?;
    device.poll(wgpu::PollType::Wait {
        submission_index: Some(submission),
        timeout: Some(Duration::from_secs(15)),
    })?;
    let samples = sampler
        .poll(&device)?
        .context("Scope readback timed out.")?;
    let gpu_readback_ms = start.elapsed().as_secs_f64() * 1000.0;
    current()?;
    let start = Instant::now();
    let measurement = samples.analyze(channel)?;
    current()?;
    Ok(ScopeCapture {
        analysis: measurement.analysis,
        adapter: adapter.get_info(),
        source_size,
        decoded_raw: color.is_some(),
        sample_size: size,
        readback_bytes: ScopeSampler::byte_len(size),
        valid_pixels: measurement.valid_pixels,
        effective_coverage: measurement.effective_coverage,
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
