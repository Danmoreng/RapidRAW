use std::{env, fs, path::PathBuf};

use super::*;

#[test]
fn unprofiled_rgb8_matches_the_linear_round_trip() -> Result<()> {
    let dir = tempfile::tempdir()?;
    let path = dir.path().join("rgb.png");
    let image = ::image::RgbImage::from_fn(256, 1, |x, _| {
        ::image::Rgb([x as u8, 255 - x as u8, (x as u8).rotate_left(2)])
    });
    image.save(&path)?;
    let original = crate::export::load_raster_source(&path)?;
    for (pixel, [r, g, b, alpha]) in image.pixels().zip(original.rgba) {
        let rgb = [r, g, b]
            .map(|sample| (srgb_encode(sample * alpha).clamp(0.0, 1.0) * 255.0).round() as u8);
        assert_eq!(pixel.0, rgb);
    }
    assert_eq!(raster_thumbnail(&path)?, image);
    Ok(())
}

#[test]
#[ignore = "requires the pinned offline model, runtime and NumPy reference fixture"]
fn agrees_with_fp32_reference() {
    let assets = PathBuf::from(env::var_os("RR_SEMANTIC_TEST_MODEL").unwrap());
    let runtime = PathBuf::from(env::var_os("RR_SEMANTIC_TEST_RUNTIME").unwrap());
    let reference = PathBuf::from(env::var_os("RR_SEMANTIC_TEST_REFERENCE").unwrap());
    let bytes = |name| fs::read(reference.join(name)).unwrap();
    let floats = |name| {
        bytes(name)
            .chunks_exact(4)
            .map(|value| f32::from_le_bytes(value.try_into().unwrap()))
            .collect::<Vec<_>>()
    };
    let positions = bytes("positions.i64")
        .chunks_exact(8)
        .map(|value| i64::from_le_bytes(value.try_into().unwrap()))
        .collect::<Vec<_>>();
    let tokens = positions
        .chunks_exact(2)
        .take_while(|coord| coord[0] >= 0)
        .count()
        / 9;
    let mut model = SemanticModel::open(&assets, &runtime).unwrap();
    assert!(model.embed_text(" ").is_err());
    assert!(model.embed_text("<|image|>").is_err());
    let query = model
        .embed_text("ein dunkles Loch in einer bemoosten Baumrinde")
        .unwrap();
    let image = model
        .embed_tensors(&image::ImageTensors {
            pixels: floats("patches.f32"),
            positions,
            tokens,
        })
        .unwrap();
    for (actual, expected) in [(query, floats("query.f32")), (image, floats("image.f32"))] {
        assert_eq!(actual.len(), expected.len());
        let largest = actual
            .iter()
            .zip(&expected)
            .map(|(actual, expected)| (actual - expected).abs())
            .fold(0.0, f32::max);
        assert!(
            largest < 1e-4,
            "FP32 reference maximum absolute error {largest}"
        );
        println!("FP32 reference maximum absolute error {largest}");
    }

    // Inject a GPU-run error at the inference boundary without depending on a driver failure.
    model.provider.status.active = provider::Preference::WebGpu;
    let result = model
        .run_with_cpu_fallback(|model| {
            if model.provider.status.active == provider::Preference::WebGpu {
                anyhow::bail!("test GPU execution failure");
            }
            let ids = model.tokens(&format!(
                "{QUERY_PREFIX}ein dunkles Loch in einer bemoosten Baumrinde"
            ))?;
            model.backbone(&ids, &[])
        })
        .unwrap();
    assert_eq!(result, query);
    assert_eq!(model.provider.status.active, provider::Preference::Cpu);
    assert!(
        model
            .provider
            .status
            .fallback
            .as_deref()
            .unwrap()
            .contains("test GPU execution failure")
    );
    assert_eq!(
        model
            .embed_text("ein dunkles Loch in einer bemoosten Baumrinde")
            .unwrap(),
        query
    );
}
