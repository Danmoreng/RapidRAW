use glam::{Vec2, Vec3};

use crate::render::color_space::srgb_decode;

pub(crate) fn grade_components(hue: f32, saturation: f32, luminance: f32) -> [f32; 3] {
    let tint = oklab_hue_direction(hue) * (saturation.clamp(0.0, 100.0) / 1000.0);
    [tint.x, tint.y, luminance / 1000.0]
}

pub(crate) fn hue_to_linear_srgb(hue_degrees: f32) -> Vec3 {
    let h = hue_degrees.rem_euclid(360.0) / 60.0;
    let x = 1.0 - ((h % 2.0) - 1.0).abs();
    let srgb = match h as u32 {
        0 => Vec3::new(1.0, x, 0.0),
        1 => Vec3::new(x, 1.0, 0.0),
        2 => Vec3::new(0.0, 1.0, x),
        3 => Vec3::new(0.0, x, 1.0),
        4 => Vec3::new(x, 0.0, 1.0),
        _ => Vec3::new(1.0, 0.0, x),
    };
    srgb.map(srgb_decode)
}

pub(crate) fn oklab_hue_direction(hue_degrees: f32) -> Vec2 {
    let rgb = hue_to_linear_srgb(hue_degrees);
    let l = (0.412_221_47 * rgb.x + 0.536_332_55 * rgb.y + 0.051_445_995 * rgb.z).cbrt();
    let m = (0.211_903_5 * rgb.x + 0.680_699_5 * rgb.y + 0.107_396_96 * rgb.z).cbrt();
    let s = (0.088_302_46 * rgb.x + 0.281_718_85 * rgb.y + 0.629_978_7 * rgb.z).cbrt();
    let ab = Vec2::new(
        1.977_998_5 * l - 2.428_592_2 * m + 0.450_593_7 * s,
        0.025_904_037 * l + 0.782_771_77 * m - 0.808_675_77 * s,
    );
    ab.normalize_or_zero()
}
