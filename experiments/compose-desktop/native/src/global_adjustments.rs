use glam::Vec3;

use crate::render::color_space::{srgb_decode, srgb_to_working};

pub(crate) fn estimate_airlight(
    rgba: &[u8],
    extent: wgpu::Extent3d,
    format: wgpu::TextureFormat,
    raw: bool,
) -> [f32; 4] {
    let stride = format.block_copy_size(None).expect("RGBA source format") as usize;
    let to_working = srgb_to_working();
    let sample = |x: u32, y: u32| -> Option<Vec3> {
        let offset = (y as usize * extent.width as usize + x as usize) * stride;
        let pixel = &rgba[offset..offset + stride];
        let channels: [f32; 4] = match format {
            wgpu::TextureFormat::Rgba16Float => std::array::from_fn(|channel| {
                let start = channel * 2;
                half::f16::from_ne_bytes(pixel[start..start + 2].try_into().unwrap()).to_f32()
            }),
            wgpu::TextureFormat::Rgba32Float => std::array::from_fn(|channel| {
                let start = channel * 4;
                f32::from_ne_bytes(pixel[start..start + 4].try_into().unwrap())
            }),
            _ => std::array::from_fn(|channel| {
                let encoded = f32::from(pixel[channel]) / 255.0;
                if channel < 3 { srgb_decode(encoded) } else { encoded }
            }),
        };
        if channels[3] < 0.5 || !channels.iter().all(|value| value.is_finite()) {
            return None;
        }
        let color = Vec3::new(channels[0], channels[1], channels[2]);
        Some((if raw { color } else { to_working * color }).max(Vec3::ZERO))
    };

    // Rank broad, bright patches by their darkest channel. Requiring several
    // nearby bright samples avoids selecting an isolated specular highlight.
    let mut patches = Vec::with_capacity(32 * 32);
    for y in 0..32 {
        for x in 0..32 {
            let mut darkest = f32::INFINITY;
            let mut color = Vec3::ZERO;
            let mut count = 0;
            for (dx, dy) in [(1, 1), (3, 1), (1, 3), (3, 3)] {
                let px = (extent.width as u64 * (x * 4 + dx) / 128) as u32;
                let py = (extent.height as u64 * (y * 4 + dy) / 128) as u32;
                let Some(rgb) = sample(px, py) else { continue };
                darkest = darkest.min(rgb.min_element());
                color += rgb;
                count += 1;
            }
            if count == 4 {
                patches.push((darkest, color * 0.25));
            }
        }
    }
    patches.sort_unstable_by(|a, b| b.0.total_cmp(&a.0));
    let count = patches.len().div_ceil(40);
    let air = if count == 0 {
        Vec3::splat(0.4)
    } else {
        (patches.into_iter().take(count).map(|(_, rgb)| rgb).sum::<Vec3>() / count as f32)
            .max(Vec3::splat(0.015))
    };
    // Pull highly tinted estimates toward neutral to keep dehaze from acting as white balance.
    let neutral = air.dot(Vec3::new(0.2627, 0.6780, 0.0593));
    let air = air.lerp(Vec3::splat(neutral), 0.45);
    [air.x, air.y, air.z, 0.0]
}
