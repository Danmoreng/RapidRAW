use std::path::Path;

use anyhow::{Result, bail};
use rapidraw_compose_preview::calibration;

fn main() -> Result<()> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let (source, output, profile, exposure, lut) = match args.as_slice() {
        [source, output, profile] => (source, output, profile, 0.0, None),
        [source, output, profile, ev] => {
            (source, output, profile, ev.to_string_lossy().parse()?, None)
        }
        [source, output, profile, ev, lut] => (
            source,
            output,
            profile,
            ev.to_string_lossy().parse()?,
            Some(Path::new(lut)),
        ),
        _ => {
            bail!("usage: calibration-render INPUT OUTPUT.tiff PROFILE [EXPOSURE_EV [TABLE.cube]]")
        }
    };
    let report = calibration::render(
        Path::new(source),
        Path::new(output),
        &profile.to_string_lossy(),
        exposure,
        lut,
    )?;
    println!("{}", serde_json::to_string(&report)?);
    Ok(())
}
