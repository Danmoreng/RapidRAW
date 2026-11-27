use serde::Serialize;

use super::guided_perspective_math::compute_max_inscribed_crop;
pub use super::guided_perspective_math::{GuideLine, compute_guided_homography, count_valid_lines};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GuidedResultJson {
    pub forward_h: [f64; 9],
    pub crop: [f64; 4],
    pub valid: bool,
    pub debug_vp: [Option<[f64; 2]>; 2],
}

fn flatten_row_major(h: &[[f64; 3]; 3]) -> [f64; 9] {
    [
        h[0][0], h[0][1], h[0][2], h[1][0], h[1][1], h[1][2], h[2][0], h[2][1], h[2][2],
    ]
}

#[tauri::command]
pub fn calculate_guided_perspective(
    lines: Vec<GuideLine>,
    width: f64,
    height: f64,
) -> GuidedResultJson {
    match compute_guided_homography(&lines, width, height) {
        Some(result) => GuidedResultJson {
            forward_h: flatten_row_major(&result.forward_h),
            crop: compute_max_inscribed_crop(&result.forward_h, width, height),
            valid: true,
            debug_vp: result.debug_vp,
        },
        None => GuidedResultJson {
            forward_h: [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0],
            crop: [0.0, 0.0, 1.0, 1.0],
            valid: false,
            debug_vp: [None, None],
        },
    }
}
