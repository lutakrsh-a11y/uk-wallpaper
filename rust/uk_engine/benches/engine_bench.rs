use std::hint::black_box;
use std::time::Instant;

use uk_engine::pacing::EngineController;
use uk_engine::planner::{plan_media_profile, MediaPlanInput};
use uk_engine::procedural::generate_procedural_frame;

fn bench_plan_media_profile() {
    let inp = MediaPlanInput {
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
        oem_code: 1,
        power_code: 1,
        scale_code: 0,
    };

    let iters = 100_000_u32;
    let start = Instant::now();
    let mut acc = 0.0_f32;
    for _ in 0..iters {
        let out = plan_media_profile(black_box(inp));
        acc += out.uv_scale_x;
    }
    let elapsed = start.elapsed();
    black_box(acc);
    let ns_per_op = elapsed.as_nanos() as f64 / iters as f64;
    println!(
        "bench plan_media_profile: {} iters in {:.2?} ({:.1} ns/op)",
        iters, elapsed, ns_per_op
    );
}

fn bench_should_submit_frame() {
    let mut ctrl = EngineController::new(2, 1080, 2400);
    ctrl.update_lifecycle(true, false, false, false, 0, 1, 0, 1_000_000_000);

    let iters = 200_000_u64;
    let start = Instant::now();
    let mut accepted = 0_u64;
    for i in 0..iters {
        let vsync = 1_000_000_000 + (i as i64) * 8_333_333;
        let pts = (i as i64 / 2) * 16_666_666;
        if ctrl.should_submit_frame(black_box(pts), black_box(vsync), false, true) {
            accepted += 1;
        }
    }
    let elapsed = start.elapsed();
    black_box(accepted);
    let ns_per_op = elapsed.as_nanos() as f64 / iters as f64;
    println!(
        "bench should_submit_frame: {} iters in {:.2?} ({:.1} ns/op, accepted={})",
        iters, elapsed, ns_per_op, accepted
    );
}

fn bench_generate_procedural_frame(w: i32, h: i32, iters: u32) {
    // Warm up LUT once.
    let _ = generate_procedural_frame(0, 16, 16, 0.0);

    let start = Instant::now();
    let mut checksum = 0_u64;
    for i in 0..iters {
        let buf = generate_procedural_frame(
            (i % 3) as i32,
            black_box(w),
            black_box(h),
            (i as f32) * 0.016,
        );
        checksum = checksum.wrapping_add(buf[0] as u64);
    }
    let elapsed = start.elapsed();
    black_box(checksum);
    let ms_per_frame = (elapsed.as_secs_f64() * 1000.0) / iters as f64;
    let mpix_per_sec = ((w as f64 * h as f64 * iters as f64) / 1_000_000.0) / elapsed.as_secs_f64();
    println!(
        "bench generate_procedural_frame ({}x{}): {} iters in {:.2?} ({:.3} ms/frame, {:.1} MPix/s)",
        w, h, iters, elapsed, ms_per_frame, mpix_per_sec
    );
}

fn main() {
    bench_plan_media_profile();
    bench_should_submit_frame();
    bench_generate_procedural_frame(256, 256, 200);
    bench_generate_procedural_frame(360, 640, 200);
}
