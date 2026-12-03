use std::path::Path;

use anyhow::{Result, bail};
use rapidraw_compose_preview::calibration;

fn main() -> Result<()> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let [source, output, stage, corrections] = args.as_slice() else {
        bail!(
            "usage: calibration-optics INPUT.CR3 OUTPUT.tiff developed|geometry|export off|ca|distortion|ca-distortion|all"
        );
    };
    let report = calibration::optics(
        Path::new(source),
        Path::new(output),
        &stage.to_string_lossy(),
        &corrections.to_string_lossy(),
    )?;
    println!("{report}");
    Ok(())
}
