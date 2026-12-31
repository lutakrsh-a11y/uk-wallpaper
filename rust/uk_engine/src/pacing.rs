//! Thread-safe engine handle registry, lifecycle state machine, and frame pacing.

use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use crate::oem::{OemFlavor, PowerProfile, ScreenTarget};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum LifecycleState {
    Detached = 0,
    SurfaceReady = 1,
    WarmStarting = 2,
    Playing = 3,
    PausedIdle = 4,
    SleepingNonVisible = 5,
    ErrorRecovering = 6,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RenderDirective {
    pub lifecycle_state_code: i32,
    pub should_decode: bool,
    pub should_render: bool,
    pub target_frame_interval_ms: i32,
    pub use_warm_fallback: bool,
}

impl RenderDirective {
    pub fn to_array(self) -> [i32; 5] {
        [
            self.lifecycle_state_code,
            if self.should_decode { 1 } else { 0 },
            if self.should_render { 1 } else { 0 },
            self.target_frame_interval_ms,
            if self.use_warm_fallback { 1 } else { 0 },
        ]
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TelemetrySnapshot {
    pub frames_rendered: i64,
    pub frames_skipped_dup: i64,
    pub frames_skipped_pacing: i64,
    pub effective_fps_milli: i64,
    pub estimated_gpu_savings_pct: i64,
}

impl TelemetrySnapshot {
    pub fn to_array(self) -> [i64; 5] {
        [
            self.frames_rendered,
            self.frames_skipped_dup,
            self.frames_skipped_pacing,
            self.effective_fps_milli,
            self.estimated_gpu_savings_pct,
        ]
    }
}

#[derive(Debug)]
pub struct EngineController {
    pub oem: OemFlavor,
    pub display_w: i32,
    pub display_h: i32,
    pub state: LifecycleState,
    visible: bool,
    target_frame_interval_ms: i32,
    warm_start_since_ns: i64,
    last_submit_vsync_ns: i64,
    last_rendered_pts_ns: i64,
    fps_window_start_ns: i64,
    fps_window_frames: i64,
    effective_fps_milli: i64,
    frames_rendered: i64,
    frames_skipped_dup: i64,
    frames_skipped_pacing: i64,
}

impl EngineController {
    pub fn new(oem_code: i32, display_w: i32, display_h: i32) -> Self {
        Self {
            oem: OemFlavor::from_code(oem_code),
            display_w: display_w.max(64),
            display_h: display_h.max(64),
            state: LifecycleState::SurfaceReady,
            visible: false,
            target_frame_interval_ms: 33,
            warm_start_since_ns: 0,
            last_submit_vsync_ns: 0,
            last_rendered_pts_ns: i64::MIN,
            fps_window_start_ns: 0,
            fps_window_frames: 0,
            effective_fps_milli: 0,
            frames_rendered: 0,
            frames_skipped_dup: 0,
            frames_skipped_pacing: 0,
        }
    }

    pub fn update_lifecycle(
        &mut self,
        visible: bool,
        is_preview: bool,
        _is_keyguard_locked: bool,
        battery_saver: bool,
        thermal_level: i32,
        power_code: i32,
        screen_target_code: i32,
        timestamp_ns: i64,
    ) -> RenderDirective {
        let _target = ScreenTarget::from_code(screen_target_code);
        let power = PowerProfile::from_code(power_code);

        let was_visible = self.visible;
        self.visible = visible;

        if !visible {
            self.state = LifecycleState::SleepingNonVisible;
            self.target_frame_interval_ms = 1000;
            self.warm_start_since_ns = 0;
            return RenderDirective {
                lifecycle_state_code: self.state as i32,
                should_decode: false,
                should_render: false,
                target_frame_interval_ms: self.target_frame_interval_ms,
                use_warm_fallback: false,
            };
        }

        if !was_visible || self.warm_start_since_ns == 0 {
            self.warm_start_since_ns = timestamp_ns;
        }

        let mut target_fps = power.fps_cap();
        if is_preview && target_fps < 30.0 {
            target_fps = 30.0;
        }
        if battery_saver {
            target_fps = target_fps.min(24.0);
        }
        if thermal_level >= 3 {
            target_fps = target_fps.min(15.0);
        } else if thermal_level == 2 {
            target_fps = target_fps.min(24.0);
        }
        // ColorOS budget devices benefit from conservative 30fps ceiling unless previewing.
        if self.oem == OemFlavor::ColorOs && !is_preview {
            target_fps = target_fps.min(30.0);
        }

        let interval_ms = (1000.0 / target_fps.max(1.0)).round() as i32;
        self.target_frame_interval_ms = interval_ms.clamp(16, 100);

        let warm_elapsed_ns = timestamp_ns.saturating_sub(self.warm_start_since_ns);
        let in_warm_window = warm_elapsed_ns < 350_000_000;

        self.state = if in_warm_window {
            LifecycleState::WarmStarting
        } else {
            LifecycleState::Playing
        };

        RenderDirective {
            lifecycle_state_code: self.state as i32,
            should_decode: true,
            should_render: true,
            target_frame_interval_ms: self.target_frame_interval_ms,
            use_warm_fallback: in_warm_window,
        }
    }

    pub fn should_submit_frame(
        &mut self,
        frame_pts_ns: i64,
        vsync_ns: i64,
        shader_animating: bool,
        decoder_updated: bool,
    ) -> bool {
        if !self.visible {
            return false;
        }

        // Duplicate frame suppression when neither decoder nor shader produced new pixels.
        if !decoder_updated && !shader_animating {
            self.frames_skipped_dup += 1;
            return false;
        }

        if decoder_updated
            && !shader_animating
            && self.last_rendered_pts_ns != i64::MIN
            && frame_pts_ns == self.last_rendered_pts_ns
        {
            self.frames_skipped_dup += 1;
            return false;
        }

        // Pacing guard with 1.5ms jitter tolerance so 60Hz vsync doesn't false-skip.
        let min_interval_ns = (self.target_frame_interval_ms as i64) * 1_000_000;
        if self.last_submit_vsync_ns > 0 && vsync_ns > self.last_submit_vsync_ns {
            let elapsed = vsync_ns - self.last_submit_vsync_ns;
            if elapsed + 1_500_000 < min_interval_ns {
                self.frames_skipped_pacing += 1;
                return false;
            }
        }

        self.last_submit_vsync_ns = vsync_ns;
        if decoder_updated {
            self.last_rendered_pts_ns = frame_pts_ns;
        }
        self.frames_rendered += 1;

        if self.fps_window_start_ns == 0 || vsync_ns <= self.fps_window_start_ns {
            self.fps_window_start_ns = vsync_ns;
            self.fps_window_frames = 1;
        } else {
            self.fps_window_frames += 1;
            let span_ns = vsync_ns - self.fps_window_start_ns;
            if span_ns >= 500_000_000 {
                // effective FPS * 1000
                self.effective_fps_milli =
                    ((self.fps_window_frames as i128 * 1_000_000_000_000_i128) / span_ns as i128)
                        as i64;
                self.fps_window_start_ns = vsync_ns;
                self.fps_window_frames = 0;
            }
        }

        true
    }

    pub fn telemetry(&self) -> TelemetrySnapshot {
        let skipped = self.frames_skipped_dup + self.frames_skipped_pacing;
        let total = self.frames_rendered + skipped;
        let savings = if total > 0 {
            ((skipped * 100) / total).clamp(0, 95)
        } else {
            let target_fps = 1000.0 / (self.target_frame_interval_ms.max(16) as f64);
            ((1.0 - (target_fps / 60.0)) * 100.0).round().clamp(0.0, 95.0) as i64
        };

        TelemetrySnapshot {
            frames_rendered: self.frames_rendered,
            frames_skipped_dup: self.frames_skipped_dup,
            frames_skipped_pacing: self.frames_skipped_pacing,
            effective_fps_milli: self.effective_fps_milli,
            estimated_gpu_savings_pct: savings,
        }
    }
}

static ENGINE_REGISTRY: OnceLock<Mutex<HashMap<i64, Arc<Mutex<EngineController>>>>> =
    OnceLock::new();
static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn registry() -> &'static Mutex<HashMap<i64, Arc<Mutex<EngineController>>>> {
    ENGINE_REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn create_engine(oem_code: i32, display_w: i32, display_h: i32) -> i64 {
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    let ctrl = Arc::new(Mutex::new(EngineController::new(
        oem_code, display_w, display_h,
    )));
    if let Ok(mut guard) = registry().lock() {
        guard.insert(handle, ctrl);
    }
    handle
}

pub fn destroy_engine(handle: i64) {
    if handle <= 0 {
        return;
    }
    if let Ok(mut guard) = registry().lock() {
        guard.remove(&handle);
    }
}

pub fn with_engine<R, F>(handle: i64, f: F) -> Option<R>
where
    F: FnOnce(&mut EngineController) -> R,
{
    if handle <= 0 {
        return None;
    }
    let arc = {
        let guard = registry().lock().ok()?;
        guard.get(&handle).cloned()?
    };
    let mut ctrl = arc.lock().ok()?;
    Some(f(&mut ctrl))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::thread;

    #[test]
    fn non_visible_sleeps_immediately_with_zero_decode_render() {
        let mut ctrl = EngineController::new(2, 1080, 2400);
        let d = ctrl.update_lifecycle(false, false, false, false, 0, 0, 0, 1_000_000_000);
        assert_eq!(d.lifecycle_state_code, LifecycleState::SleepingNonVisible as i32);
        assert!(!d.should_decode);
        assert!(!d.should_render);
        assert!(!ctrl.should_submit_frame(100, 1_016_000_000, true, true));
    }

    #[test]
    fn thermal_and_battery_saver_throttle_fps() {
        let mut ctrl = EngineController::new(1, 1600, 2560);
        let quality = ctrl.update_lifecycle(true, false, false, false, 0, 0, 0, 1_000_000_000);
        let saver = ctrl.update_lifecycle(true, false, false, true, 0, 0, 0, 2_000_000_000);
        let hot = ctrl.update_lifecycle(true, false, false, false, 3, 0, 0, 3_000_000_000);

        assert!(quality.target_frame_interval_ms <= 17);
        assert!(saver.target_frame_interval_ms >= 40);
        assert!(hot.target_frame_interval_ms >= 65);
    }

    #[test]
    fn duplicate_and_high_refresh_pacing_suppression() {
        let mut ctrl = EngineController::new(2, 1080, 2400);
        // Balanced -> 30fps (~33ms interval)
        ctrl.update_lifecycle(true, false, false, false, 0, 1, 0, 1_000_000_000);

        // First frame submits.
        assert!(ctrl.should_submit_frame(10_000, 1_000_000_000, false, true));
        // Next 120Hz vsync (+8.3ms) should be suppressed by pacing.
        assert!(!ctrl.should_submit_frame(20_000, 1_008_333_333, false, true));
        // Same PTS at +40ms without shader animation -> suppressed as duplicate.
        assert!(!ctrl.should_submit_frame(10_000, 1_040_000_000, false, true));
        // Idle vsync (neither decoder nor shader updated) -> suppressed as duplicate.
        assert!(!ctrl.should_submit_frame(30_000, 1_080_000_000, false, false));
        // New frame at +40ms -> submits.
        assert!(ctrl.should_submit_frame(30_000, 1_080_000_000, false, true));

        let t = ctrl.telemetry();
        assert_eq!(t.frames_rendered, 2);
        assert_eq!(t.frames_skipped_dup, 2);
        assert_eq!(t.frames_skipped_pacing, 1);
        assert!(t.estimated_gpu_savings_pct > 0);
    }

    #[test]
    fn registry_concurrent_destroy_is_safe() {
        let handle = create_engine(2, 1080, 2400);
        let t1 = thread::spawn(move || {
            for i in 0..200 {
                let _ = with_engine(handle, |c| {
                    c.update_lifecycle(true, false, false, false, 0, 1, 0, i * 16_000_000)
                });
            }
        });
        let t2 = thread::spawn(move || {
            destroy_engine(handle);
        });
        t1.join().unwrap();
        t2.join().unwrap();
        assert!(with_engine(handle, |_| ()).is_none());
    }
}
