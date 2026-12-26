// Compile the same RapidRAW development sources in both desktop entry points.
#[path = "../../../../src-tauri/src/decode/as_shot_metadata.rs"]
pub mod as_shot_metadata;
#[path = "../../../../src-tauri/src/decode/baseline_exposure.rs"]
pub mod baseline_exposure;
#[path = "../../../../src-tauri/src/decode/camera_match.rs"]
pub mod camera_match;
#[path = "../../../../src-tauri/src/decode/capture_metadata.rs"]
mod capture_metadata;
#[path = "../../../../src-tauri/src/decode/demosaic.rs"]
pub mod demosaic;
#[path = "../../../../src-tauri/src/decode/develop.rs"]
pub mod develop;
#[path = "../../../../src-tauri/src/decode/embedded_preview.rs"]
pub mod embedded_preview;
#[path = "../../../../src-tauri/src/decode/gpu_scope.rs"]
mod gpu_scope;
#[path = "../../../../src-tauri/src/decode/hot_pixels.rs"]
pub mod hot_pixels;
#[path = "../../../../src-tauri/src/decode/image_conversion.rs"]
pub mod image_conversion;
#[path = "../../../../src-tauri/src/decode/multi_exposure.rs"]
pub mod multi_exposure;
#[path = "../../../../src-tauri/src/decode/orientation.rs"]
pub mod orientation;
#[path = "../../../../src-tauri/src/decode/raw_processing.rs"]
pub mod raw_processing;
#[path = "../../../../src-tauri/src/decode/white_balance.rs"]
pub mod white_balance;

mod gpu_fallback {
    use std::ffi::c_int;
    use std::sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, Ordering},
    };
    use std::time::Instant;

    use anyhow::{Result, ensure};

    use super::super::render::gpu::context::DecodeGpu;
    pub(crate) use super::gpu_scope::scoped;

    static PREFER_GPU: AtomicBool = AtomicBool::new(true);

    #[unsafe(no_mangle)]
    extern "C" fn raw_set_gpu_preference(enabled: c_int) {
        PREFER_GPU.store(enabled != 0, Ordering::Release);
    }

    pub struct Load {
        pub pixels: usize,
        pub demosaic: bool,
    }

    struct Worker {
        gpu: DecodeGpu,
        failed_at: Option<usize>,
    }

    fn open_worker() -> Result<Worker> {
        let adapter = pollster::block_on(crate::renderer::vulkan_instance().request_adapter(
            &wgpu::RequestAdapterOptions {
                power_preference: wgpu::PowerPreference::HighPerformance,
                ..Default::default()
            },
        ))?;
        let info = adapter.get_info();
        ensure!(
            info.device_type != wgpu::DeviceType::Cpu,
            "No hardware Vulkan adapter"
        );
        let supported = adapter.limits();
        let limits = wgpu::Limits {
            max_buffer_size: supported.max_buffer_size.min(768 << 20),
            max_storage_buffer_binding_size: supported
                .max_storage_buffer_binding_size
                .min(512 << 20),
            ..Default::default()
        };
        let (device, queue) =
            pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
                label: Some("RapidRAW RAW development"),
                required_limits: limits.clone(),
                ..Default::default()
            }))?;
        eprintln!(
            "RapidRAW RAW development: {} ({:?})",
            info.name, info.backend
        );
        Ok(Worker {
            gpu: DecodeGpu {
                device: Arc::new(device),
                queue: Arc::new(queue),
                limits,
            },
            failed_at: None,
        })
    }

    pub fn on_gpu<T>(load: Load, run: impl FnOnce(&DecodeGpu) -> Result<T>) -> Option<T> {
        if !PREFER_GPU.load(Ordering::Acquire) {
            return None;
        }
        static WORKER: OnceLock<Option<Mutex<Worker>>> = OnceLock::new();
        let worker = WORKER
            .get_or_init(|| match open_worker() {
                Ok(worker) => Some(Mutex::new(worker)),
                Err(error) => {
                    eprintln!("RapidRAW RAW development falls back to CPU: {error:#}");
                    None
                }
            })
            .as_ref()?;
        // A background indexing or export job must not enqueue competing compute on
        // the decode worker or wait for resources held by a different RAW load.
        let mut worker = worker.try_lock().ok()?;
        let bytes = (load.pixels as u64).checked_mul(12)?;
        if bytes > worker.gpu.limits.max_storage_buffer_binding_size
            || worker.failed_at.is_some_and(|limit| load.pixels >= limit)
        {
            return None;
        }
        let started = Instant::now();
        match scoped(&worker.gpu.device, || run(&worker.gpu)) {
            Ok(image) => {
                if std::env::var_os("RAPIDRAW_COMPOSE_TRACE").is_some() {
                    let phase = if load.demosaic {
                        "mosaic and finish"
                    } else {
                        "finish"
                    };
                    eprintln!(
                        "RapidRAW RAW Vulkan: {phase}, {} pixels, {:.1} ms",
                        load.pixels,
                        started.elapsed().as_secs_f64() * 1000.0
                    );
                }
                Some(image)
            }
            Err(error) => {
                worker.failed_at = Some(load.pixels);
                eprintln!("RapidRAW RAW development falls back to CPU: {error:#}");
                None
            }
        }
    }
}
