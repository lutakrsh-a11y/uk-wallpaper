//! Deterministic, ultra-fast RGBA8888 procedural wallpaper & warm-start generator.
//!
//! Uses a precomputed 1024-entry squared-sine wave LUT, separable row/column
//! wave tables, row-hoisted color scaling, and 4x4 ordered Bayer dithering to
//! generate smooth OLED-ready gradients without 8-bit banding in <1 ms.

use std::f32::consts::TAU;
use std::sync::OnceLock;

use crate::oem::PresetId;

const LUT_SIZE: usize = 1024;
const LUT_MASK: usize = LUT_SIZE - 1;
const MAX_DIMENSION: i32 = 4096;

static WAVE_LUT: OnceLock<[i32; LUT_SIZE]> = OnceLock::new();

// 4x4 Bayer ordered dither matrix centered around 0 in [-8, 7].
const BAYER_4X4: [i32; 16] = [
    -8, 0, -6, 2,
    4, -4, 6, -2,
    -5, 3, -7, 1,
    7, -1, 5, -3,
];

fn wave_lut() -> &'static [i32; LUT_SIZE] {
    WAVE_LUT.get_or_init(|| {
        let mut table = [0_i32; LUT_SIZE];
        for (i, slot) in table.iter_mut().enumerate() {
            let angle = (i as f32) * TAU / (LUT_SIZE as f32);
            let norm = (angle.sin() + 1.0) * 0.5;
            *slot = (norm * norm * 1024.0).round() as i32;
        }
        table
    })
}

#[derive(Clone, Copy)]
struct Palette {
    base: [i32; 3],
    mid: [i32; 3],
    accent: [i32; 3],
    freq_x1: i32,
    freq_y1: i32,
    freq_x2: i32,
    freq_y2: i32,
    radial: bool,
}

fn palette_for(preset: PresetId) -> Palette {
    match preset {
        PresetId::ObsidianAurora => Palette {
            base: [6, 9, 20],
            mid: [0, 238, 162],
            accent: [42, 168, 255],
            freq_x1: 760,
            freq_y1: 520,
            freq_x2: 1120,
            freq_y2: 880,
            radial: false,
        },
        PresetId::EmeraldPulse => Palette {
            base: [4, 18, 20],
            mid: [0, 245, 155],
            accent: [18, 215, 235],
            freq_x1: 920,
            freq_y1: 920,
            freq_x2: 640,
            freq_y2: 1240,
            radial: true,
        },
        PresetId::SolarPrism => Palette {
            base: [16, 8, 22],
            mid: [255, 196, 18],
            accent: [255, 76, 122],
            freq_x1: 840,
            freq_y1: 680,
            freq_x2: 1280,
            freq_y2: 720,
            radial: false,
        },
    }
}

/// Generates a deterministic `width * height * 4` RGBA8888 pixel buffer.
pub fn generate_procedural_frame(
    preset_code: i32,
    width: i32,
    height: i32,
    time_sec: f32,
) -> Vec<u8> {
    if width <= 0 || height <= 0 {
        return Vec::new();
    }
    let w = width.min(MAX_DIMENSION) as usize;
    let h = height.min(MAX_DIMENSION) as usize;
    let preset = PresetId::from_code(preset_code);
    let pal = palette_for(preset);
    let lut = wave_lut();

    let mut out = vec![0_u8; w * h * 4];

    let safe_time = if time_sec.is_finite() {
        time_sec as f64
    } else {
        0.0
    };
    // Reduce phase modulo 2 * LUT_SIZE so both full and `>> 1` shifted phases stay exact and overflow-free.
    let period = (LUT_SIZE * 2) as f64;
    let t_phase1 = (safe_time * 165.0).rem_euclid(period).round() as i32;
    let t_phase2 = (safe_time * 115.0).rem_euclid(period).round() as i32;

    // Precompute primary and secondary column terms (O(W)) without inner-loop branching.
    let mut col_s1 = Vec::with_capacity(w);
    let mut col_s2 = Vec::with_capacity(w);
    let inv_w = 1024.0 / (w.max(1) as f32);
    for x in 0..w {
        let nx = ((x as f32) * inv_w) as i32; // 0..1024
        let c1 = if pal.radial {
            let dx = nx - 512;
            ((dx * dx) >> 9).wrapping_sub(t_phase1)
        } else {
            ((nx * pal.freq_x1) >> 10).wrapping_add(t_phase1)
        };
        let c2 = ((nx * pal.freq_x2) >> 10).wrapping_sub(t_phase2);
        col_s1.push(c1);
        col_s2.push(c2);
    }

    // Precompute row terms (O(H)).
    let mut row_s1 = Vec::with_capacity(h);
    let mut row_s2 = Vec::with_capacity(h);
    let mut row_env = Vec::with_capacity(h);
    let inv_h = 1024.0 / (h.max(1) as f32);
    for y in 0..h {
        let ny = ((y as f32) * inv_h) as i32; // 0..1024
        let r1 = if pal.radial {
            let dy = ny - 512;
            (dy * dy) >> 9
        } else {
            ((ny * pal.freq_y1) >> 10).wrapping_add(t_phase2 >> 1)
        };
        let r2 = ((ny * pal.freq_y2) >> 10).wrapping_add(t_phase1 >> 1);
        let dist_mid = (ny - 480).abs();
        let env = (1024 - ((dist_mid * 3) >> 1)).clamp(220, 1024);
        row_s1.push(r1);
        row_s2.push(r2);
        row_env.push(env);
    }

    let dm_r = pal.mid[0] - pal.base[0];
    let dm_g = pal.mid[1] - pal.base[1];
    let dm_b = pal.mid[2] - pal.base[2];
    let da_r = pal.accent[0] - pal.base[0];
    let da_g = pal.accent[1] - pal.base[1];
    let da_b = pal.accent[2] - pal.base[2];

    let base_r = pal.base[0] << 20;
    let base_g = pal.base[1] << 20;
    let base_b = pal.base[2] << 20;

    for (y, row_bytes) in out.chunks_exact_mut(w * 4).enumerate() {
        let rp1 = row_s1[y];
        let rp2 = row_s2[y];
        let env = row_env[y];

        // Hoist envelope scaling into row-constant color deltas (fits comfortably in i32).
        let row_dm_r = dm_r * env;
        let row_dm_g = dm_g * env;
        let row_dm_b = dm_b * env;
        let row_da_r = (da_r * env) >> 1;
        let row_da_g = (da_g * env) >> 1;
        let row_da_b = (da_b * env) >> 1;

        let bayer_row = (y & 3) << 2;
        let d_row = [
            BAYER_4X4[bayer_row] << 15,
            BAYER_4X4[bayer_row + 1] << 15,
            BAYER_4X4[bayer_row + 2] << 15,
            BAYER_4X4[bayer_row + 3] << 15,
        ];

        for ((x, px), (&cs1, &cs2)) in row_bytes
            .chunks_exact_mut(4)
            .enumerate()
            .zip(col_s1.iter().zip(col_s2.iter()))
        {
            let w1 = lut[(cs1.wrapping_add(rp1) as usize) & LUT_MASK];
            let w2 = lut[(cs2.wrapping_sub(rp2) as usize) & LUT_MASK];
            let dither = d_row[x & 3];

            let r = base_r + row_dm_r * w1 + row_da_r * w2 + dither;
            let g = base_g + row_dm_g * w1 + row_da_g * w2 + dither;
            let b = base_b + row_dm_b * w1 + row_da_b * w2 + dither;

            px[0] = (r >> 20).clamp(0, 255) as u8;
            px[1] = (g >> 20).clamp(0, 255) as u8;
            px[2] = (b >> 20).clamp(0, 255) as u8;
            px[3] = 255;
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_expected_size_deterministically_with_opaque_alpha() {
        let a = generate_procedural_frame(0, 128, 128, 1.25);
        let b = generate_procedural_frame(0, 128, 128, 1.25);
        assert_eq!(a.len(), 128 * 128 * 4);
        assert_eq!(a, b);
        assert!(a.chunks_exact(4).all(|px| px[3] == 255));
    }

    #[test]
    fn presets_produce_distinct_outputs_and_animate_over_time() {
        let aurora = generate_procedural_frame(0, 64, 64, 0.5);
        let emerald = generate_procedural_frame(1, 64, 64, 0.5);
        let solar = generate_procedural_frame(2, 64, 64, 0.5);
        let aurora_later = generate_procedural_frame(0, 64, 64, 2.5);

        assert_ne!(aurora, emerald);
        assert_ne!(aurora, solar);
        assert_ne!(emerald, solar);
        assert_ne!(aurora, aurora_later);
    }

    #[test]
    fn invalid_dimensions_return_empty() {
        assert!(generate_procedural_frame(0, 0, 100, 0.0).is_empty());
        assert!(generate_procedural_frame(1, 100, -5, 0.0).is_empty());
    }
}
