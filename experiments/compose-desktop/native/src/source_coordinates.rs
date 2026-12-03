use crate::lens::{DISTORTION, DistortionWarp, LensWarp};
use crate::lens_profile::LensProfile;
use crate::recipe::Edit;

/// Inverts the display shader's crop, rotation, perspective and lens distortion.
pub(crate) struct SourceCoordinates {
    edit: Edit,
    size: [f32; 2],
    perspective: Option<glam::DMat3>,
    lens: Option<DistortionWarp>,
}

impl SourceCoordinates {
    pub(crate) fn new(width: u32, height: u32, edit: Edit, lens: Option<LensProfile>) -> Self {
        let perspective = edit.perspective.inverse(width, height);
        let lens = lens
            .filter(|profile| {
                edit.lens_corrections & DISTORTION != 0 && profile.distortion.is_some()
            })
            .and_then(|profile| LensWarp::new(profile, width, height)
                .distortion_for_edit(edit.lens_corrections, edit.lens_distortion_adjustment));
        Self {
            edit,
            size: [width as f32, height as f32],
            perspective,
            lens,
        }
    }

    pub(crate) fn pixel_at(&self, [u, v]: [f32; 2]) -> Option<[f32; 2]> {
        let [u, v] = match self.edit.quarter_turns {
            1 => [v, 1.0 - u],
            2 => [1.0 - u, 1.0 - v],
            3 => [1.0 - v, u],
            _ => [u, v],
        };
        let [left, top, right, bottom] = self.edit.crop;
        let [width, height] = self.size;
        let center = [width * 0.5, height * 0.5];
        let x = (left + (right - left) * u - 0.5) * width;
        let y = (top + (bottom - top) * v - 0.5) * height;
        let (sin, cos) = self.edit.angle.to_radians().sin_cos();
        let mut offset = [cos * x + sin * y, -sin * x + cos * y];
        if let Some(inverse) = self.perspective {
            let mapped = inverse
                * glam::DVec3::new(
                    f64::from(offset[0] / width),
                    f64::from(offset[1] / height),
                    1.0,
                );
            if mapped.z.abs() < 1e-6 {
                return None;
            }
            offset = [
                (mapped.x / mapped.z) as f32 * width,
                (mapped.y / mapped.z) as f32 * height,
            ];
        }
        let mut point = [center[0] + offset[0] - 0.5, center[1] + offset[1] - 0.5];
        if let Some(lens) = &self.lens {
            point = lens.source_point(point, center);
        }
        ((-0.5..width - 0.5).contains(&point[0]) && (-0.5..height - 0.5).contains(&point[1]))
            .then_some(point)
    }

    pub(crate) fn normalized_at(&self, uv: [f32; 2]) -> Option<[f32; 2]> {
        let [x, y] = self.pixel_at(uv)?;
        Some([(x + 0.5) / self.size[0], (y + 0.5) / self.size[1]])
    }
}
