//! GLSL shader parameter computation for adaptive sharpening, AMOLED dimming,
//! anti-banding dithering, warm-start crossfade, and subtle vignette/contrast.

use crate::oem::PowerProfile;

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ShaderParams {
    pub sharpen_strength: f32,
    pub dim_factor: f32,
    pub dither_amp: f32,
    pub fade_alpha: f32,
    pub vignette_strength: f32,
    pub contrast_boost: f32,
}

impl ShaderParams {
    pub fn to_array(self) -> [f32; 6] {
        [
            self.sharpen_strength,
            self.dim_factor,
            self.dither_amp,
            self.fade_alpha,
            self.vignette_strength,
            self.contrast_boost,
        ]
    }
}

pub fn compute_shader_params(
    render_w: i32,
    render_h: i32,
    decode_w: i32,
    decode_h: i32,
    dim_percent: i32,
    power_code: i32,
    fade_alpha: f32,
    time_sec: f32,
) -> ShaderParams {
    let profile = PowerProfile::from_code(power_code);

    let rw = render_w.max(1) as f32;
    let rh = render_h.max(1) as f32;
    let dw = decode_w.max(1) as f32;
    let dh = decode_h.max(1) as f32;

    // Upscale ratio relative to decoded frame area/edge.
    let scale_x = rw / dw;
    let scale_y = rh / dh;
    let upscale = scale_x.max(scale_y);

    let base_sharpen = if upscale > 1.05 {
        ((upscale - 1.0) * 0.28 + 0.10).clamp(0.10, 0.34)
    } else {
        0.06
    };
    let sharpen_strength = match profile {
        PowerProfile::Quality => base_sharpen,
        PowerProfile::Balanced => base_sharpen * 0.90,
        PowerProfile::Eco => base_sharpen * 0.72,
    };

    let clamped_dim = dim_percent.clamp(0, 60) as f32;
    let dim_factor = (1.0 - clamped_dim / 100.0).clamp(0.40, 1.0);

    // Stronger 8-bit OLED dithering when dimmed to suppress shadow banding.
    let dither_amp = if clamped_dim >= 25.0 {
        2.1 / 255.0
    } else {
        1.4 / 255.0
    };

    let clamped_fade = if fade_alpha.is_finite() {
        fade_alpha.clamp(0.0, 1.0)
    } else {
        1.0
    };

    // Gentle organic breath on vignette (bounded +/- 0.01) for preset/live polish.
    let safe_time = if time_sec.is_finite() {
        (time_sec as f64).rem_euclid(std::f64::consts::TAU * 2.0) as f32
    } else {
        0.0
    };
    let raw_breath = (safe_time * 0.5).sin() * 0.008;
    let breath = if raw_breath.is_finite() { raw_breath } else { 0.0 };
    let vignette_strength = match profile {
        PowerProfile::Quality => (0.08 + breath).clamp(0.04, 0.12),
        PowerProfile::Balanced => (0.06 + breath).clamp(0.03, 0.10),
        PowerProfile::Eco => 0.04,
    };

    let contrast_boost = match profile {
        PowerProfile::Quality => 1.04,
        PowerProfile::Balanced => 1.02,
        PowerProfile::Eco => 1.00,
    };

    ShaderParams {
        sharpen_strength,
        dim_factor,
        dither_amp,
        fade_alpha: clamped_fade,
        vignette_strength,
        contrast_boost,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dim_and_fade_clamping() {
        let p0 = compute_shader_params(1080, 2400, 1080, 2400, 0, 0, 1.5, 0.0);
        assert!((p0.dim_factor - 1.0).abs() < 1e-6);
        assert!((p0.fade_alpha - 1.0).abs() < 1e-6);

        let p60 = compute_shader_params(1080, 2400, 1080, 2400, 90, 0, -0.5, 0.0);
        assert!((p60.dim_factor - 0.40).abs() < 1e-6);
        assert!((p60.fade_alpha - 0.0).abs() < 1e-6);
        assert!(p60.dither_amp > p0.dither_amp);
    }

    #[test]
    fn upscale_increases_sharpening() {
        let native = compute_shader_params(1080, 2400, 1080, 2400, 10, 0, 1.0, 1.0);
        let upscaled = compute_shader_params(1600, 2560, 720, 1280, 10, 0, 1.0, 1.0);
        assert!(upscaled.sharpen_strength > native.sharpen_strength);
    }
}
