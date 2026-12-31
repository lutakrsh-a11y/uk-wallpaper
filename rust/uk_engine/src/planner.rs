//! Media compatibility planner & GLES UV transform calculator.
//!
//! Explicitly separates **coded** video dimensions `(video_w, video_h)` from
//! **oriented** display dimensions after `rotation_deg`, and evaluates both
//! decoder and encoder `VideoCapabilities` (including alignment and swap support).

use crate::oem::{OemFlavor, PowerProfile, ScaleMode};

#[derive(Debug, Clone, Copy)]
pub struct MediaPlanInput {
    pub video_w: i32,
    pub video_h: i32,
    pub rotation_deg: i32,
    pub video_fps: f32,
    pub video_bitrate: i32,
    pub dec_max_w: i32,
    pub dec_max_h: i32,
    pub dec_max_fps: f32,
    pub dec_supports_swapped: bool,
    pub dec_w_align: i32,
    pub dec_h_align: i32,
    pub enc_max_w: i32,
    pub enc_max_h: i32,
    pub enc_max_fps: f32,
    pub enc_w_align: i32,
    pub enc_h_align: i32,
    pub is_hdr_or_unsupported: bool,
    pub display_w: i32,
    pub display_h: i32,
    pub oem_code: i32,
    pub power_code: i32,
    pub scale_code: i32,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MediaPlanOutput {
    pub needs_transcode: bool,
    pub decode_w: i32,
    pub decode_h: i32,
    pub render_surface_w: i32,
    pub render_surface_h: i32,
    pub target_fps: f32,
    pub target_bitrate_bps: i32,
    pub uv_scale_x: f32,
    pub uv_scale_y: f32,
    pub uv_offset_x: f32,
    pub uv_offset_y: f32,
    pub gpu_savings_pct: i32,
}

impl MediaPlanOutput {
    pub fn to_array(self) -> [f32; 12] {
        [
            if self.needs_transcode { 1.0 } else { 0.0 },
            self.decode_w as f32,
            self.decode_h as f32,
            self.render_surface_w as f32,
            self.render_surface_h as f32,
            self.target_fps,
            self.target_bitrate_bps as f32,
            self.uv_scale_x,
            self.uv_scale_y,
            self.uv_offset_x,
            self.uv_offset_y,
            self.gpu_savings_pct as f32,
        ]
    }
}

fn gcd(mut a: i32, mut b: i32) -> i32 {
    a = a.abs().max(1);
    b = b.abs().max(1);
    while b != 0 {
        let t = a % b;
        a = b;
        b = t;
    }
    a.max(1)
}

fn lcm(a: i32, b: i32) -> i32 {
    let a = a.max(1);
    let b = b.max(1);
    (a / gcd(a, b)).saturating_mul(b)
}

fn align_down(val: i32, align: i32, min_val: i32) -> i32 {
    let a = align.max(1);
    let floored = (val / a) * a;
    floored.max(min_val)
}

fn align_even(val: i32) -> i32 {
    (val & !1).max(64)
}

pub fn plan_media_profile(input: MediaPlanInput) -> MediaPlanOutput {
    let oem = OemFlavor::from_code(input.oem_code);
    let power = PowerProfile::from_code(input.power_code);
    let scale_mode = ScaleMode::from_code(input.scale_code);

    let disp_w = input.display_w.max(64);
    let disp_h = input.display_h.max(64);

    let coded_w = if input.video_w > 0 { input.video_w } else { disp_w };
    let coded_h = if input.video_h > 0 { input.video_h } else { disp_h };

    let (def_dec_w, def_dec_h, def_dec_fps) = oem.default_decoder_caps();
    let dec_max_w = if input.dec_max_w > 0 { input.dec_max_w } else { def_dec_w };
    let dec_max_h = if input.dec_max_h > 0 { input.dec_max_h } else { def_dec_h };
    let dec_max_fps = if input.dec_max_fps > 1.0 {
        input.dec_max_fps
    } else {
        def_dec_fps
    };

    let enc_max_w = if input.enc_max_w > 0 {
        input.enc_max_w
    } else {
        dec_max_w.min(1920)
    };
    let enc_max_h = if input.enc_max_h > 0 {
        input.enc_max_h
    } else {
        dec_max_h.min(1080)
    };
    let enc_max_fps = if input.enc_max_fps > 1.0 {
        input.enc_max_fps
    } else {
        30.0
    };

    // 1. Evaluate decoder compatibility on CODED dimensions before rotation.
    let direct_fit = coded_w <= dec_max_w && coded_h <= dec_max_h;
    let swapped_fit =
        input.dec_supports_swapped && coded_w <= dec_max_h && coded_h <= dec_max_w;
    let under_4k_budget = (coded_w as i64) * (coded_h as i64) <= 3840_i64 * 2160_i64;
    let fps_supported = input.video_fps <= 0.0 || input.video_fps <= dec_max_fps + 0.5;

    let needs_transcode = input.is_hdr_or_unsupported
        || (!direct_fit && !swapped_fit)
        || !under_4k_budget
        || !fps_supported;

    // 2. Compute safe decode/transcode dimensions.
    let (decode_w, decode_h) = if needs_transcode {
        let align_w = lcm(lcm(input.dec_w_align, input.enc_w_align), 16).min(64);
        let align_h = lcm(lcm(input.dec_h_align, input.enc_h_align), 16).min(64);

        let bound_w = dec_max_w.min(enc_max_w).max(align_w);
        let bound_h = dec_max_h.min(enc_max_h).max(align_h);

        let scale_w = bound_w as f32 / coded_w as f32;
        let scale_h = bound_h as f32 / coded_h as f32;
        let mut downscale = scale_w.min(scale_h).min(1.0);

        // Also enforce 4K pixel budget if codec limits were unusually large.
        let scaled_area = (coded_w as f64 * downscale as f64) * (coded_h as f64 * downscale as f64);
        let max_area = (3840.0 * 2160.0) as f64;
        if scaled_area > max_area {
            downscale *= (max_area / scaled_area).sqrt() as f32;
        }

        let raw_w = ((coded_w as f32) * downscale).round() as i32;
        let raw_h = ((coded_h as f32) * downscale).round() as i32;

        let w = align_down(raw_w.min(bound_w), align_w, align_w.min(bound_w));
        let h = align_down(raw_h.min(bound_h), align_h, align_h.min(bound_h));
        (w, h)
    } else {
        (coded_w, coded_h)
    };

    // 3. Compute oriented video dimensions after rotation_deg for UV mapping.
    let norm_rot = ((input.rotation_deg % 360) + 360) % 360;
    let is_swapped_rot = norm_rot == 90 || norm_rot == 270;
    let (oriented_w, oriented_h) = if is_swapped_rot {
        (decode_h, decode_w)
    } else {
        (decode_w, decode_h)
    };

    // 4. Compute optimal SurfaceHolder render buffer size.
    let (oem_max_edge, oem_max_area) = oem.surface_caps();
    let profile_scale = power.display_scale();
    let profile_max_area = power.max_pixel_budget().min(oem_max_area);

    let codec_long = dec_max_w.max(dec_max_h);
    let codec_short = dec_max_w.min(dec_max_h);

    let mut surf_w = (disp_w as f32) * profile_scale;
    let mut surf_h = (disp_h as f32) * profile_scale;

    // Bound against OEM surface long edge & oriented codec long/short edges.
    let disp_long = surf_w.max(surf_h);
    let disp_short = surf_w.min(surf_h);
    let max_allowed_long = oem_max_edge.min(codec_long) as f32;
    let max_allowed_short = oem_max_edge.min(codec_short) as f32;

    let mut edge_clamp = 1.0_f32;
    if disp_long > max_allowed_long {
        edge_clamp = edge_clamp.min(max_allowed_long / disp_long);
    }
    if disp_short > max_allowed_short {
        edge_clamp = edge_clamp.min(max_allowed_short / disp_short);
    }
    surf_w *= edge_clamp;
    surf_h *= edge_clamp;

    let area = (surf_w as f64) * (surf_h as f64);
    if area > profile_max_area as f64 {
        let area_scale = (profile_max_area as f64 / area).sqrt() as f32;
        surf_w *= area_scale;
        surf_h *= area_scale;
    }

    let render_surface_w = align_even(surf_w.round() as i32);
    let render_surface_h = align_even(surf_h.round() as i32);

    // 5. Compute target FPS and bitrate.
    let mut fps_cap = power.fps_cap().min(dec_max_fps);
    if needs_transcode {
        fps_cap = fps_cap.min(enc_max_fps);
    }
    let target_fps = if input.video_fps > 1.0 {
        input.video_fps.min(fps_cap).max(1.0)
    } else {
        fps_cap.max(1.0)
    };

    let base_bpp = 0.11_f32;
    let raw_bitrate = (decode_w as f32)
        * (decode_h as f32)
        * target_fps
        * base_bpp
        * power.bitrate_multiplier();
    let target_bitrate_bps = if !needs_transcode && input.video_bitrate > 0 {
        input.video_bitrate.clamp(500_000, 28_000_000)
    } else {
        (raw_bitrate.round() as i32).clamp(1_500_000, 24_000_000)
    };

    // 6. Compute normalized GLES UV transform using ORIENTED dimensions.
    let video_aspect = (oriented_w.max(1) as f32) / (oriented_h.max(1) as f32);
    let view_aspect = (render_surface_w.max(1) as f32) / (render_surface_h.max(1) as f32);

    let (uv_scale_x, uv_scale_y) = compute_uv_scale(video_aspect, view_aspect, scale_mode);
    let uv_offset_x = (1.0 - uv_scale_x) * 0.5;
    let uv_offset_y = (1.0 - uv_scale_y) * 0.5;

    // 7. Compute estimated GPU pixel/fill-rate savings vs full-res 60fps baseline.
    let baseline_work = (disp_w as f64) * (disp_h as f64) * 60.0;
    let actual_work = (render_surface_w as f64) * (render_surface_h as f64) * (target_fps as f64);
    let gpu_savings_pct = if baseline_work > 0.0 {
        (((1.0 - actual_work / baseline_work) * 100.0).round() as i32).clamp(0, 95)
    } else {
        0
    };

    MediaPlanOutput {
        needs_transcode,
        decode_w,
        decode_h,
        render_surface_w,
        render_surface_h,
        target_fps,
        target_bitrate_bps,
        uv_scale_x,
        uv_scale_y,
        uv_offset_x,
        uv_offset_y,
        gpu_savings_pct,
    }
}

fn compute_uv_scale(video_aspect: f32, view_aspect: f32, mode: ScaleMode) -> (f32, f32) {
    let ratio = (video_aspect / view_aspect).max(view_aspect / video_aspect);

    match mode {
        ScaleMode::CenterCrop => {
            if video_aspect > view_aspect {
                (view_aspect / video_aspect, 1.0)
            } else {
                (1.0, video_aspect / view_aspect)
            }
        }
        ScaleMode::FitLetterbox => {
            if video_aspect > view_aspect {
                (1.0, video_aspect / view_aspect)
            } else {
                (view_aspect / video_aspect, 1.0)
            }
        }
        ScaleMode::SmartFill => {
            if ratio <= 1.65 {
                // Moderate mismatch: full-bleed center crop with zero black bars.
                if video_aspect > view_aspect {
                    (view_aspect / video_aspect, 1.0)
                } else {
                    (1.0, video_aspect / view_aspect)
                }
            } else {
                // Extreme orientation mismatch (e.g. 16:9 on 9:20): smoothly relax
                // toward fit while maintaining 1:1 aspect ratio so subject isn't over-cropped.
                let t = ((ratio - 1.65) / 2.35).clamp(0.0, 0.55);
                if video_aspect > view_aspect {
                    let crop_x = view_aspect / video_aspect;
                    let sx = crop_x + (1.0 - crop_x) * t;
                    let sy = sx * (video_aspect / view_aspect);
                    (sx, sy)
                } else {
                    let crop_y = video_aspect / view_aspect;
                    let sy = crop_y + (1.0 - crop_y) * t;
                    let sx = sy * (view_aspect / video_aspect);
                    (sx, sy)
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base_input() -> MediaPlanInput {
        MediaPlanInput {
            video_w: 1080,
            video_h: 1920,
            rotation_deg: 0,
            video_fps: 30.0,
            video_bitrate: 8_000_000,
            dec_max_w: 3840,
            dec_max_h: 2160,
            dec_max_fps: 60.0,
            dec_supports_swapped: true,
            dec_w_align: 2,
            dec_h_align: 2,
            enc_max_w: 1920,
            enc_max_h: 1080,
            enc_max_fps: 30.0,
            enc_w_align: 16,
            enc_h_align: 16,
            is_hdr_or_unsupported: false,
            display_w: 1080,
            display_h: 2400,
            oem_code: 2, // OxygenOS
            power_code: 1, // Balanced
            scale_code: 1, // CenterCrop
        }
    }

    #[test]
    fn hyperos_portrait_video_without_swap_support_triggers_mod16_transcode() {
        let mut inp = base_input();
        inp.oem_code = 1; // HyperOS
        inp.display_w = 1600;
        inp.display_h = 2560;
        inp.video_w = 1600;
        inp.video_h = 2560;
        inp.dec_max_w = 3840;
        inp.dec_max_h = 2160;
        inp.dec_supports_swapped = false;
        inp.enc_max_w = 1920;
        inp.enc_max_h = 1080;

        let out = plan_media_profile(inp);
        assert!(out.needs_transcode);
        assert_eq!(out.decode_w % 16, 0);
        assert_eq!(out.decode_h % 16, 0);
        assert!(out.decode_w <= 1920);
        assert!(out.decode_h <= 1080);
    }

    #[test]
    fn hyperos_portrait_video_with_swap_support_decodes_directly() {
        let mut inp = base_input();
        inp.oem_code = 1; // HyperOS
        inp.display_w = 1600;
        inp.display_h = 2560;
        inp.video_w = 1600;
        inp.video_h = 2560;
        inp.dec_max_w = 3840;
        inp.dec_max_h = 2160;
        inp.dec_supports_swapped = true;
        inp.power_code = 0; // Quality

        let out = plan_media_profile(inp);
        assert!(!out.needs_transcode);
        assert_eq!(out.decode_w, 1600);
        assert_eq!(out.decode_h, 2560);
        assert_eq!(out.render_surface_w, 1600);
        assert_eq!(out.render_surface_h, 2560);
    }

    #[test]
    fn rotated_90_coded_landscape_uses_oriented_portrait_for_uv() {
        let mut inp = base_input();
        inp.video_w = 1920;
        inp.video_h = 1080;
        inp.rotation_deg = 90;
        inp.dec_max_w = 1920;
        inp.dec_max_h = 1080;
        inp.dec_supports_swapped = false;
        inp.display_w = 1080;
        inp.display_h = 2400;
        inp.scale_code = 1; // CenterCrop

        let out = plan_media_profile(inp);
        // Coded 1920x1080 fits decoder directly without transcode.
        assert!(!out.needs_transcode);
        // Oriented is 1080x1920 (aspect 0.5625) on 1080x2400 (aspect 0.45):
        // video is wider than screen, so CenterCrop crops X, keeps Y = 1.0.
        assert!((out.uv_scale_y - 1.0).abs() < 1e-4);
        assert!(out.uv_scale_x < 1.0);
        assert!((out.uv_scale_x / out.uv_scale_y - (0.45 / 0.5625)).abs() < 0.02);
    }

    #[test]
    fn hdr_or_unsupported_forces_transcode_with_mod16_alignment() {
        let mut inp = base_input();
        inp.is_hdr_or_unsupported = true;
        inp.video_w = 1080;
        inp.video_h = 1920;
        inp.enc_max_w = 1920;
        inp.enc_max_h = 1080;

        let out = plan_media_profile(inp);
        assert!(out.needs_transcode);
        assert_eq!(out.decode_w % 16, 0);
        assert_eq!(out.decode_h % 16, 0);
    }

    #[test]
    fn power_profiles_scale_surface_and_fps() {
        let mut inp = base_input();
        inp.video_fps = 60.0;

        inp.power_code = 0; // Quality
        let q = plan_media_profile(inp);
        inp.power_code = 1; // Balanced
        let b = plan_media_profile(inp);
        inp.power_code = 2; // Eco
        let e = plan_media_profile(inp);

        assert!(q.render_surface_w >= b.render_surface_w);
        assert!(b.render_surface_w >= e.render_surface_w);
        assert_eq!(q.target_fps, 60.0);
        assert_eq!(b.target_fps, 30.0);
        assert_eq!(e.target_fps, 24.0);
        assert!(e.gpu_savings_pct > b.gpu_savings_pct);
        assert!(b.gpu_savings_pct >= q.gpu_savings_pct);
    }

    #[test]
    fn scale_modes_preserve_aspect_ratio() {
        let mut inp = base_input();
        // 16:9 landscape video on 9:20 portrait display
        inp.video_w = 1920;
        inp.video_h = 1080;
        inp.rotation_deg = 0;
        inp.display_w = 1080;
        inp.display_h = 2400;

        inp.scale_code = 0; // SmartFill
        let smart = plan_media_profile(inp);
        inp.scale_code = 1; // CenterCrop
        let crop = plan_media_profile(inp);
        inp.scale_code = 2; // FitLetterbox
        let fit = plan_media_profile(inp);

        assert!((crop.uv_scale_y - 1.0).abs() < 1e-5);
        assert!(crop.uv_scale_x < 0.5);
        assert!((fit.uv_scale_x - 1.0).abs() < 1e-5);
        assert!(fit.uv_scale_y > 1.0);
        assert!(smart.uv_scale_x > crop.uv_scale_x);
        assert!(smart.uv_scale_x <= fit.uv_scale_x);
    }
}
