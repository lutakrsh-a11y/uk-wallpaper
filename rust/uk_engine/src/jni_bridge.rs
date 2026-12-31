//! JNI bridge exporting native methods for `com.uk.livewallpaper.nativeengine.UkNativeEngine`.

use jni::objects::{JByteArray, JClass, JFloatArray, JIntArray, JLongArray};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::pacing::{create_engine, destroy_engine, with_engine};
use crate::planner::{plan_media_profile, MediaPlanInput};
use crate::procedural::generate_procedural_frame;
use crate::shader_params::compute_shader_params;

fn make_float_array<'local>(env: &mut JNIEnv<'local>, slice: &[f32]) -> JFloatArray<'local> {
    match env.new_float_array(slice.len() as i32) {
        Ok(arr) => {
            let _ = env.set_float_array_region(&arr, 0, slice);
            arr
        }
        Err(_) => JFloatArray::default(),
    }
}

fn make_int_array<'local>(env: &mut JNIEnv<'local>, slice: &[i32]) -> JIntArray<'local> {
    match env.new_int_array(slice.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, slice);
            arr
        }
        Err(_) => JIntArray::default(),
    }
}

fn make_long_array<'local>(env: &mut JNIEnv<'local>, slice: &[i64]) -> JLongArray<'local> {
    match env.new_long_array(slice.len() as i32) {
        Ok(arr) => {
            let _ = env.set_long_array_region(&arr, 0, slice);
            arr
        }
        Err(_) => JLongArray::default(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativeCreateEngine(
    _env: JNIEnv,
    _class: JClass,
    oem_code: jint,
    display_w: jint,
    display_h: jint,
) -> jlong {
    create_engine(oem_code, display_w, display_h)
}

#[no_mangle]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativeDestroyEngine(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    destroy_engine(handle);
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativePlanMediaProfile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    video_w: jint,
    video_h: jint,
    rotation_deg: jint,
    video_fps: jfloat,
    video_bitrate: jint,
    dec_max_w: jint,
    dec_max_h: jint,
    dec_max_fps: jfloat,
    dec_supports_swapped: jboolean,
    dec_w_align: jint,
    dec_h_align: jint,
    enc_max_w: jint,
    enc_max_h: jint,
    enc_max_fps: jfloat,
    enc_w_align: jint,
    enc_h_align: jint,
    is_hdr_or_unsupported: jboolean,
    display_w: jint,
    display_h: jint,
    oem_code: jint,
    power_code: jint,
    scale_code: jint,
) -> JFloatArray<'local> {
    let out = plan_media_profile(MediaPlanInput {
        video_w,
        video_h,
        rotation_deg,
        video_fps,
        video_bitrate,
        dec_max_w,
        dec_max_h,
        dec_max_fps,
        dec_supports_swapped: dec_supports_swapped != JNI_FALSE,
        dec_w_align,
        dec_h_align,
        enc_max_w,
        enc_max_h,
        enc_max_fps,
        enc_w_align,
        enc_h_align,
        is_hdr_or_unsupported: is_hdr_or_unsupported != JNI_FALSE,
        display_w,
        display_h,
        oem_code,
        power_code,
        scale_code,
    });
    make_float_array(&mut env, &out.to_array())
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativeUpdateLifecycle<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    visible: jboolean,
    is_preview: jboolean,
    is_keyguard_locked: jboolean,
    battery_saver: jboolean,
    thermal_level: jint,
    power_code: jint,
    screen_target_code: jint,
    timestamp_ns: jlong,
) -> JIntArray<'local> {
    let arr = with_engine(handle, |ctrl| {
        ctrl.update_lifecycle(
            visible != JNI_FALSE,
            is_preview != JNI_FALSE,
            is_keyguard_locked != JNI_FALSE,
            battery_saver != JNI_FALSE,
            thermal_level,
            power_code,
            screen_target_code,
            timestamp_ns,
        )
        .to_array()
    })
    .unwrap_or([0, 0, 0, 1000, 0]);
    make_int_array(&mut env, &arr)
}

#[no_mangle]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativeShouldSubmitFrame(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    frame_pts_ns: jlong,
    vsync_ns: jlong,
    shader_animating: jboolean,
    decoder_updated: jboolean,
) -> jboolean {
    let submit = with_engine(handle, |ctrl| {
        ctrl.should_submit_frame(
            frame_pts_ns,
            vsync_ns,
            shader_animating != JNI_FALSE,
            decoder_updated != JNI_FALSE,
        )
    })
    .unwrap_or(false);
    if submit { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativeComputeShaderParams<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    render_w: jint,
    render_h: jint,
    decode_w: jint,
    decode_h: jint,
    dim_percent: jint,
    power_code: jint,
    fade_alpha: jfloat,
    time_sec: jfloat,
) -> JFloatArray<'local> {
    let params = compute_shader_params(
        render_w,
        render_h,
        decode_w,
        decode_h,
        dim_percent,
        power_code,
        fade_alpha,
        time_sec,
    );
    make_float_array(&mut env, &params.to_array())
}

#[no_mangle]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativeGetTelemetry<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JLongArray<'local> {
    let arr = with_engine(handle, |ctrl| ctrl.telemetry().to_array())
        .unwrap_or([0, 0, 0, 0, 0]);
    make_long_array(&mut env, &arr)
}

#[no_mangle]
pub extern "system" fn Java_com_uk_livewallpaper_nativeengine_UkNativeEngine_nativeGenerateProceduralFrame<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    preset_code: jint,
    width: jint,
    height: jint,
    time_sec: jfloat,
) -> JByteArray<'local> {
    let bytes = generate_procedural_frame(preset_code, width, height, time_sec);
    env.byte_array_from_slice(&bytes).unwrap_or_default()
}
