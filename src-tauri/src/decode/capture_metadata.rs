#[derive(Clone, Copy, Default)]
pub struct Capture {
    pub radius: Option<f32>,
    pub camera: Option<[[f32; 3]; 3]>,
}
