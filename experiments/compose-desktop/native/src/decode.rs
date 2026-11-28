// Compile the same RapidRAW development sources in both desktop entry points.
#[path = "../../../../src-tauri/src/decode/as_shot_metadata.rs"]
pub mod as_shot_metadata;
#[path = "../../../../src-tauri/src/decode/baseline_exposure.rs"]
pub mod baseline_exposure;
#[path = "../../../../src-tauri/src/decode/capture_metadata.rs"]
mod capture_metadata;
#[path = "../../../../src-tauri/src/decode/demosaic.rs"]
pub mod demosaic;
#[path = "../../../../src-tauri/src/decode/develop.rs"]
pub mod develop;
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
    use super::super::render::gpu::context::DecodeGpu;
    pub(crate) use super::gpu_scope::scoped;

    pub struct Load {
        pub pixels: usize,
        pub demosaic: bool,
    }

    // Decode uses RapidRAW's existing CPU path. Editing and presentation use
    // the viewport's independent, long-lived Vulkan device.
    pub fn on_gpu<T>(_load: Load, _run: impl FnOnce(&DecodeGpu) -> anyhow::Result<T>) -> Option<T> {
        None
    }
}
