#[path = "../../../../src-tauri/src/merge/focus/align.rs"]
pub mod align;
#[path = "../../../../src-tauri/src/merge/raster.rs"]
pub mod raster;

pub mod focus {
    pub use super::align;
}
