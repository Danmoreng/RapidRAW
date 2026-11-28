use serde::{Deserialize, Serialize};

use crate::decode::baseline_exposure::RawExposure;
use crate::decode::white_balance::WhiteBalance;

#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
pub struct AsShot {
    pub white_balance: WhiteBalance,
    pub exposure: RawExposure,
    pub source_peak: f32,
}

impl AsShot {
    pub fn reference() -> Self {
        Self {
            white_balance: WhiteBalance::reference(),
            exposure: RawExposure::default(),
            source_peak: 1.0,
        }
    }
}
