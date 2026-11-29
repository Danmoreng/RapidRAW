use std::path::Path;

use anyhow::{Result, bail};
use rapidraw_compose_preview::calibration;

fn main() -> Result<()> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let (source, output, config) = match args.as_slice() {
        [source, output] => (source, output, None),
        [source, output, config] => (source, output, Some(Path::new(config))),
        _ => bail!("usage: calibration-scopes INPUT NEW_OUTPUT_DIRECTORY [RECIPE.json]"),
    };
    let report = calibration::scopes(Path::new(source), Path::new(output), config)?;
    println!("{}", serde_json::to_string(&report)?);
    Ok(())
}
