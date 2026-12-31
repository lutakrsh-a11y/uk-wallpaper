//! Gate 2 Challenger Probes for `uk_engine`.
//!
//! Empirically probes boundary inputs, extreme floats, Redmi Pad Pro / OEM
//! compatibility invariants, multi-threaded handle registry concurrency,
//! procedural frame generation bounds/determinism, and efficiency invariants.

use std::sync::{Arc, Barrier};
use std::thread;

use uk_engine::oem::{OemFlavor, PowerProfile, ScaleMode};
use uk_engine::pacing::{create_engine, destroy_engine, with_engine, EngineController};
use uk_engine::planner::{plan_media_profile, MediaPlanInput};
use uk_engine::procedural::generate_procedural_frame;
use uk_engine::shader_params::compute_shader_params;

fn redmi_pad_pro_input() -> MediaPlanInput {
    MediaPlanInput {
        video_w: 1600,
        video_h: 2560,
        rotation_deg: 0,
        video_fps: 60.0,
        video_bitrate: 18_000_000,
        dec_max_w: 3840,
        dec_max_h: 2160,
        dec_max_fps: 60.0,
        dec_supports_swapped: false,
        dec_w_align: 2,
        dec_h_align: 2,
        enc_max_w: 1920,
        enc_max_h: 1080,
        enc_max_fps: 30.0,
        enc_w_align: 16,
        enc_h_align: 16,
        is_hdr_or_unsupported: false,
        display_w: 1600,
        display_h: 2560,
        oem_code: OemFlavor::HyperOs as i32,
        power_code: PowerProfile::Quality as i32,
        scale_code: ScaleMode::SmartFill as i32,
    }
}

fn assert_plan_finite_and_valid(out: uk_engine::planner::MediaPlanOutput, label: &str) {
    assert!(
        out.decode_w >= 1 && out.decode_h >= 1,
        "{label}: invalid decode dims {}x{}",
        out.decode_w,
        out.decode_h
    );
    if out.needs_transcode {
        assert!(
            out.decode_w >= 16 && out.decode_h >= 16,
            "{label}: transcoded decode dims must be >=16: {}x{}",
            out.decode_w,
            out.decode_h
        );
    }
    assert!(
        out.render_surface_w >= 64 && out.render_surface_h >= 64,
        "{label}: invalid render surface {}x{}",
        out.render_surface_w,
        out.render_surface_h
    );
    assert_eq!(out.render_surface_w % 2, 0, "{label}: render_surface_w not even");
    assert_eq!(out.render_surface_h % 2, 0, "{label}: render_surface_h not even");
    assert!(
        out.target_fps.is_finite() && out.target_fps >= 1.0 && out.target_fps <= 120.0,
        "{label}: invalid target_fps {}",
        out.target_fps
    );
    assert!(
        out.target_bitrate_bps >= 500_000,
        "{label}: invalid bitrate {}",
        out.target_bitrate_bps
    );
    for (idx, val) in [
        out.uv_scale_x,
        out.uv_scale_y,
        out.uv_offset_x,
        out.uv_offset_y,
    ]
    .iter()
    .enumerate()
    {
        assert!(val.is_finite(), "{label}: UV[{idx}] is not finite: {val}");
    }
    assert!(out.uv_scale_x > 0.0 && out.uv_scale_y > 0.0, "{label}: non-positive uv_scale");
    assert!(
        (0..=95).contains(&out.gpu_savings_pct),
        "{label}: gpu_savings_pct out of bounds: {}",
        out.gpu_savings_pct
    );
}

#[test]
fn probe_extreme_and_degenerate_video_dimensions() {
    let mut inp = redmi_pad_pro_input();

    // 0x0 degenerate video -> falls back to display bounds cleanly
    inp.video_w = 0;
    inp.video_h = 0;
    let out_0 = plan_media_profile(inp);
    assert_plan_finite_and_valid(out_0, "0x0");

    // Negative dimensions
    inp.video_w = -1920;
    inp.video_h = -1080;
    let out_neg = plan_media_profile(inp);
    assert_plan_finite_and_valid(out_neg, "neg");

    // 1x1 tiny video
    inp.video_w = 1;
    inp.video_h = 1;
    let out_1x1 = plan_media_profile(inp);
    assert_plan_finite_and_valid(out_1x1, "1x1");

    // 1x1 with HDR forced transcode -> must still produce mod-16 >= 16 dims
    inp.is_hdr_or_unsupported = true;
    let out_1x1_hdr = plan_media_profile(inp);
    assert_plan_finite_and_valid(out_1x1_hdr, "1x1_hdr");
    assert!(out_1x1_hdr.needs_transcode);
    assert_eq!(out_1x1_hdr.decode_w % 16, 0);
    assert_eq!(out_1x1_hdr.decode_h % 16, 0);

    // 8K (7680x4320) -> must force transcode and downscale within codec + 4K pixel budget
    inp = redmi_pad_pro_input();
    inp.video_w = 7680;
    inp.video_h = 4320;
    let out_8k = plan_media_profile(inp);
    assert_plan_finite_and_valid(out_8k, "8K");
    assert!(out_8k.needs_transcode, "8K must trigger transcode");
    assert!((out_8k.decode_w as i64) * (out_8k.decode_h as i64) <= 3840_i64 * 2160_i64);
    assert_eq!(out_8k.decode_w % 16, 0);
    assert_eq!(out_8k.decode_h % 16, 0);
}

#[test]
fn probe_extreme_fps_bitrate_and_alignment() {
    for &fps in &[0.0_f32, -30.0, 0.25, f32::NAN, f32::INFINITY, f32::NEG_INFINITY, 240.0] {
        let mut inp = redmi_pad_pro_input();
        inp.video_w = 1920;
        inp.video_h = 1080;
        inp.video_fps = fps;
        inp.video_bitrate = -5_000_000;
        inp.dec_w_align = 0;
        inp.dec_h_align = 0;
        inp.enc_w_align = 16;
        inp.enc_h_align = 16;

        let out = plan_media_profile(inp);
        assert_plan_finite_and_valid(out, &format!("fps={fps:?}"));
        if fps.is_nan() || fps == f32::INFINITY || fps > 60.5 {
            assert!(out.needs_transcode, "fps={fps:?} should force transcode");
        }
    }

    // Negative and zero alignments + zero/negative codec caps
    let mut inp = redmi_pad_pro_input();
    inp.video_w = 4096;
    inp.video_h = 2160;
    inp.dec_w_align = 0;
    inp.dec_h_align = -8;
    inp.enc_w_align = 16;
    inp.enc_h_align = 16;
    inp.dec_max_w = 0;
    inp.dec_max_h = 0;
    inp.dec_max_fps = f32::NAN;
    inp.enc_max_w = -1;
    inp.enc_max_h = 0;
    inp.enc_max_fps = 0.0;
    inp.display_w = 0;
    inp.display_h = 0;
    let out = plan_media_profile(inp);
    assert_plan_finite_and_valid(out, "zero_caps_and_align");
    assert!(out.needs_transcode);
    assert_eq!(out.decode_w % 16, 0);
    assert_eq!(out.decode_h % 16, 0);
}

#[test]
fn probe_rotation_angles_and_redmi_pad_pro_swap_matrix() {
    let rotations = [0, 90, 180, 270, 360, -90];
    let mut portrait_uv = None;
    let mut landscape_uv = None;

    for &rot in &rotations {
        let mut inp = redmi_pad_pro_input();
        inp.video_w = 1920;
        inp.video_h = 1080;
        inp.rotation_deg = rot;
        inp.scale_code = ScaleMode::CenterCrop as i32;
        let out = plan_media_profile(inp);
        assert_plan_finite_and_valid(out, &format!("rot={rot}"));

        let norm = ((rot % 360) + 360) % 360;
        if norm == 90 || norm == 270 {
            if let Some(prev) = portrait_uv {
                assert_eq!(prev, (out.uv_scale_x, out.uv_scale_y));
            }
            portrait_uv = Some((out.uv_scale_x, out.uv_scale_y));
        } else {
            if let Some(prev) = landscape_uv {
                assert_eq!(prev, (out.uv_scale_x, out.uv_scale_y));
            }
            landscape_uv = Some((out.uv_scale_x, out.uv_scale_y));
        }
    }
    assert_ne!(portrait_uv, landscape_uv);

    // Redmi Pad Pro (1600x2560): dec_supports_swapped = false vs true
    let mut no_swap = redmi_pad_pro_input();
    no_swap.dec_supports_swapped = false;
    let out_no_swap = plan_media_profile(no_swap);
    assert!(out_no_swap.needs_transcode);
    assert_eq!(out_no_swap.decode_w % 16, 0);
    assert_eq!(out_no_swap.decode_h % 16, 0);
    assert!(out_no_swap.decode_w <= no_swap.enc_max_w);
    assert!(out_no_swap.decode_h <= no_swap.enc_max_h);

    let mut with_swap = redmi_pad_pro_input();
    with_swap.dec_supports_swapped = true;
    let out_with_swap = plan_media_profile(with_swap);
    assert!(!out_with_swap.needs_transcode);
    assert_eq!(out_with_swap.decode_w, 1600);
    assert_eq!(out_with_swap.decode_h, 2560);
    assert_eq!(out_with_swap.render_surface_w, 1600);
    assert_eq!(out_with_swap.render_surface_h, 2560);

    // Redmi Pad Pro with coded 2560x1600 rotated 90 deg -> fits directly even with dec_supports_swapped = false
    let mut coded_landscape_rot90 = redmi_pad_pro_input();
    coded_landscape_rot90.video_w = 2560;
    coded_landscape_rot90.video_h = 1600;
    coded_landscape_rot90.rotation_deg = 90;
    coded_landscape_rot90.dec_supports_swapped = false;
    let out_rot90 = plan_media_profile(coded_landscape_rot90);
    assert!(!out_rot90.needs_transcode);
    assert_eq!(out_rot90.decode_w, 2560);
    assert_eq!(out_rot90.decode_h, 1600);
    assert!((out_rot90.uv_scale_x - 1.0).abs() < 1e-4);
    assert!((out_rot90.uv_scale_y - 1.0).abs() < 1e-4);
}

#[test]
fn probe_multithreaded_jni_registry_concurrency_stress() {
    // Seed shared handles and exercise invalid handles concurrently.
    let shared_handles: Arc<Vec<i64>> = Arc::new(
        (0..16)
            .map(|i| create_engine(i % 4, 1080, 2400))
            .collect(),
    );

    let thread_count = 12;
    let barrier = Arc::new(Barrier::new(thread_count));
    let mut joins = Vec::with_capacity(thread_count);

    for tid in 0..thread_count {
        let shared = Arc::clone(&shared_handles);
        let b = Arc::clone(&barrier);
        joins.push(thread::spawn(move || {
            b.wait();
            let mut local_handles = Vec::new();
            for step in 0..400_i64 {
                let h = if step % 5 == 0 {
                    let nh = create_engine((tid as i32) % 4, 1600, 2560);
                    local_handles.push(nh);
                    nh
                } else if step % 5 == 1 {
                    shared[(step as usize + tid) % shared.len()]
                } else if step % 5 == 2 {
                    // Destroy a shared or local handle concurrently
                    let victim = if let Some(lh) = local_handles.pop() {
                        lh
                    } else {
                        shared[(step as usize + tid) % shared.len()]
                    };
                    destroy_engine(victim);
                    victim
                } else if step % 5 == 3 {
                    // Invalid / negative / extreme handles
                    match step % 3 {
                        0 => 0,
                        1 => -999,
                        _ => i64::MAX,
                    }
                } else {
                    shared[(tid * 3 + step as usize) % shared.len()]
                };

                let ts = (step + 1) * 16_666_666;
                let _ = with_engine(h, |ctrl| {
                    let d = ctrl.update_lifecycle(
                        step % 7 != 0,
                        step % 3 == 0,
                        step % 2 == 0,
                        step % 11 == 0,
                        (step % 4) as i32,
                        (step % 3) as i32,
                        (step % 2) as i32,
                        ts,
                    );
                    let _ = ctrl.should_submit_frame(ts, ts + 8_000_000, step % 4 == 0, true);
                    let snap = ctrl.telemetry();
                    assert!(snap.estimated_gpu_savings_pct <= 95);
                    d
                });
            }

            for lh in local_handles {
                destroy_engine(lh);
            }
        }));
    }

    for j in joins {
        j.join().expect("worker thread must not panic or deadlock");
    }

    for &h in shared_handles.iter() {
        destroy_engine(h);
        assert!(with_engine(h, |_| ()).is_none());
    }
    // Double destroy on already-destroyed and invalid handles must be a no-op
    for &h in &[0_i64, -1, i64::MIN, i64::MAX, shared_handles[0]] {
        destroy_engine(h);
        assert!(with_engine(h, |_| ()).is_none());
    }
}

#[test]
fn probe_procedural_frame_bounds_determinism_and_extreme_time() {
    assert!(generate_procedural_frame(0, 0, 0, 0.0).is_empty());
    assert!(generate_procedural_frame(1, 0, 100, 0.0).is_empty());
    assert!(generate_procedural_frame(2, 100, 0, 0.0).is_empty());

    let p1x1 = generate_procedural_frame(0, 1, 1, 0.0);
    assert_eq!(p1x1.len(), 4);
    assert_eq!(p1x1[3], 0xFF);

    let a = generate_procedural_frame(1, 360, 640, 12.345);
    let b = generate_procedural_frame(1, 360, 640, 12.345);
    assert_eq!(a.len(), 360 * 640 * 4);
    assert_eq!(a, b);
    assert!(a.chunks_exact(4).all(|px| px[3] == 0xFF));

    // Extreme time_sec probes: negative, huge finite, NaN, Infinity
    for &t in &[-1e6_f32, 0.0, 1e6, 1e9, f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
        let buf = generate_procedural_frame(2, 32, 32, t);
        assert_eq!(buf.len(), 32 * 32 * 4, "t={t:?}");
        assert!(buf.chunks_exact(4).all(|px| px[3] == 0xFF), "t={t:?}");
    }
}

#[test]
fn probe_shader_params_extreme_floats() {
    for &t in &[0.0_f32, -1e6, 1e6, f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
        for &fade in &[0.0_f32, 0.5, 1.0, f32::NAN, f32::INFINITY, -f32::INFINITY] {
            let p = compute_shader_params(1600, 2560, 720, 1280, 30, 0, fade, t);
            let arr = p.to_array();
            for (idx, val) in arr.iter().enumerate() {
                assert!(
                    val.is_finite(),
                    "compute_shader_params produced non-finite value at [{idx}]={val} for t={t:?}, fade={fade:?}"
                );
            }
        }
    }
}

#[test]
fn probe_efficiency_invariants() {
    // 1. !visible ALWAYS sets should_decode == false and should_render == false
    for oem in 0..=3 {
        for power in 0..=2 {
            for thermal in 0..=4 {
                for &is_preview in &[false, true] {
                    for &keyguard in &[false, true] {
                        for &saver in &[false, true] {
                            let mut ctrl = EngineController::new(oem, 1600, 2560);
                            // First wake it up
                            let _ = ctrl.update_lifecycle(
                                true,
                                is_preview,
                                keyguard,
                                saver,
                                thermal,
                                power,
                                0,
                                1_000_000_000,
                            );
                            // Now hide it
                            let d = ctrl.update_lifecycle(
                                false,
                                is_preview,
                                keyguard,
                                saver,
                                thermal,
                                power,
                                0,
                                1_016_000_000,
                            );
                            assert!(!d.should_decode);
                            assert!(!d.should_render);
                            assert!(!ctrl.should_submit_frame(1_016_000_000, 1_032_000_000, true, true));
                        }
                    }
                }
            }
        }
    }

    // 2. Duplicate PTS with !shader_animating ALWAYS skips frame submission
    for power in 0..=2 {
        let mut ctrl = EngineController::new(1, 1600, 2560);
        ctrl.update_lifecycle(true, false, false, false, 0, power, 0, 1_000_000_000);
        assert!(ctrl.should_submit_frame(500_000_000, 1_000_000_000, false, true));
        for step in 1..=20_i64 {
            let vsync = 1_000_000_000 + step * 100_000_000;
            assert!(
                !ctrl.should_submit_frame(500_000_000, vsync, false, true),
                "duplicate PTS must skip when !shader_animating (power={power}, step={step})"
            );
        }
    }

    // 3. Eco surface pixel count <= Balanced <= Quality pixel count across devices
    for &(dw, dh) in &[(720, 1600), (1080, 2400), (1600, 2560), (1440, 3200)] {
        for oem in 0..=3 {
            let mut inp = redmi_pad_pro_input();
            inp.oem_code = oem;
            inp.display_w = dw;
            inp.display_h = dh;

            inp.power_code = PowerProfile::Quality as i32;
            let q = plan_media_profile(inp);
            inp.power_code = PowerProfile::Balanced as i32;
            let b = plan_media_profile(inp);
            inp.power_code = PowerProfile::Eco as i32;
            let e = plan_media_profile(inp);

            let px_q = (q.render_surface_w as i64) * (q.render_surface_h as i64);
            let px_b = (b.render_surface_w as i64) * (b.render_surface_h as i64);
            let px_e = (e.render_surface_w as i64) * (e.render_surface_h as i64);

            assert!(
                px_e <= px_b && px_b <= px_q,
                "pixel count ordering violated for {dw}x{dh} oem={oem}: Eco={px_e}, Balanced={px_b}, Quality={px_q}"
            );
        }
    }
}
