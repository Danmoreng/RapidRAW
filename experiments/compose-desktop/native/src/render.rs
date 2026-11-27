#[path = "../../../../src-tauri/src/render/agx.rs"]
pub mod agx;
#[path = "../../../../src-tauri/src/render/color_grading.rs"]
pub mod color_grading;
#[path = "../../../../src-tauri/src/render/color_space.rs"]
pub mod color_space;
#[path = "../../../../src-tauri/src/render/hdr.rs"]
pub mod hdr;
#[path = "../../../../src-tauri/src/render/lut_table.rs"]
pub mod lut_table;
#[path = "../../../../src-tauri/src/render/monochrome.rs"]
pub mod monochrome;

pub mod gpu {
    pub mod context {
        use std::sync::Arc;

        pub struct DecodeGpu {
            pub device: Arc<wgpu::Device>,
            pub queue: Arc<wgpu::Queue>,
            pub limits: wgpu::Limits,
        }
    }
}
