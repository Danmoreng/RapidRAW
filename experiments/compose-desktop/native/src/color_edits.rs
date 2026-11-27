use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};

pub(crate) const CURVE_POINTS: usize = 12;
pub(crate) const COLOR_RANGES: usize = 8;
pub(crate) const CURVE_SAMPLES: usize = 256;

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(try_from = "Vec<[f32; 2]>", into = "Vec<[f32; 2]>")]
pub(crate) struct Curve {
    count: usize,
    points: [[f32; 2]; CURVE_POINTS],
}

impl Curve {
    pub(crate) fn new(points: &[[f32; 2]]) -> Result<Self> {
        if points.is_empty() {
            return Ok(Self::default());
        }
        ensure!(
            (2..=CURVE_POINTS).contains(&points.len())
                && points.iter().flatten().all(|v| (0.0..=1.0).contains(v))
                && points[0][0] == 0.0
                && points[points.len() - 1][0] == 1.0
                && points
                    .windows(2)
                    .all(|pair| pair[1][0] - pair[0][0] >= 0.001),
            "Invalid RGB curve points."
        );
        if points.iter().all(|[x, y]| x == y) {
            return Ok(Self::default());
        }
        let mut curve = Self {
            count: points.len(),
            ..Self::default()
        };
        curve.points[..curve.count].copy_from_slice(points);
        Ok(curve)
    }

    pub(crate) fn points(&self) -> &[[f32; 2]] {
        &self.points[..self.count]
    }

    // Adapted from apply_curve in src-tauri/src/shaders/shader.wgsl. Evaluate once
    // per settings update, then interpolate the table in the shared photo shader.
    pub(crate) fn sample(&self, x: f32) -> f32 {
        let points = self.points();
        if points.is_empty() {
            return x;
        }
        let i = points[1..]
            .partition_point(|p| p[0] < x)
            .min(points.len() - 2);
        let [x1, y1] = points[i];
        let [x2, y2] = points[i + 1];
        let run = x2 - x1;
        let slope = (y2 - y1) / run;
        let tangent = |other: f32| {
            if slope * other > 0.0 {
                (slope + other) * 0.5
            } else {
                0.0
            }
        };
        let mut left = if i == 0 {
            slope
        } else {
            let [x0, y0] = points[i - 1];
            tangent((y1 - y0) / (x1 - x0))
        };
        let mut right = if let Some(&[x3, y3]) = points.get(i + 2) {
            tangent((y3 - y2) / (x3 - x2))
        } else {
            slope
        };
        let length = left.hypot(right);
        if length > 3.0 * slope.abs() && length > 0.0 {
            let scale = 3.0 * slope.abs() / length;
            left *= scale;
            right *= scale;
        }
        let t = (x - x1) / run;
        let u = 1.0 - t;
        (u * u * ((1.0 + 2.0 * t) * y1 + t * run * left)
            + t * t * ((3.0 - 2.0 * t) * y2 - u * run * right))
            .clamp(0.0, 1.0)
    }
}

impl TryFrom<Vec<[f32; 2]>> for Curve {
    type Error = anyhow::Error;

    fn try_from(points: Vec<[f32; 2]>) -> Result<Self> {
        Self::new(&points)
    }
}

impl From<Curve> for Vec<[f32; 2]> {
    fn from(curve: Curve) -> Self {
        curve.points().to_vec()
    }
}

pub(crate) fn curves_default(curves: &[Curve; 4]) -> bool {
    curves.iter().all(|curve| curve.points().is_empty())
}

pub(crate) fn mixer_default(mixer: &[[f32; 3]; COLOR_RANGES]) -> bool {
    mixer.iter().flatten().all(|v| *v == 0.0)
}
