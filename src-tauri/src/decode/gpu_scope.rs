use anyhow::{Result, anyhow};

pub fn capture_errors<T>(
    device: &wgpu::Device,
    run: impl FnOnce() -> T,
) -> (T, Option<wgpu::Error>) {
    let out_of_memory = device.push_error_scope(wgpu::ErrorFilter::OutOfMemory);
    let invalid = device.push_error_scope(wgpu::ErrorFilter::Validation);
    let internal = device.push_error_scope(wgpu::ErrorFilter::Internal);
    let output = run();
    let internal = pollster::block_on(internal.pop());
    let invalid = pollster::block_on(invalid.pop());
    let error = pollster::block_on(out_of_memory.pop())
        .or(invalid)
        .or(internal);
    (output, error)
}

pub(crate) fn scoped<T>(device: &wgpu::Device, run: impl FnOnce() -> Result<T>) -> Result<T> {
    match capture_errors(device, run) {
        (_, Some(error)) => Err(anyhow!("{}", error)),
        (result, None) => result,
    }
}
