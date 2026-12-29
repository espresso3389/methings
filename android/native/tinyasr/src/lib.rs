// SPDX-License-Identifier: Apache-2.0
//! Native Android JNI wrapper for tinyasr (streaming STT, file transcription, and tinylid).

use std::path::Path;
use std::sync::Arc;
use std::time::Instant;

use serde::Serialize;
use tinyasr::{Event, Models, Options, Session, Transcription, Word};

#[derive(Serialize)]
struct JsonWord<'a> {
    text: &'a str,
    start: f32,
    end: f32,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    join: bool,
}

impl<'a> From<&'a Word> for JsonWord<'a> {
    fn from(w: &'a Word) -> Self {
        Self {
            text: &w.text,
            start: w.start,
            end: w.end,
            join: w.join,
        }
    }
}

#[derive(Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum JsonEvent<'a> {
    Commit { words: Vec<JsonWord<'a>> },
    Replace { words: Vec<JsonWord<'a>> },
    Partial { open: Vec<JsonWord<'a>>, tail: Vec<JsonWord<'a>> },
    Eou { at: f32, p: f32 },
}

pub fn serialize_events(events: &[Event]) -> String {
    let items: Vec<JsonEvent<'_>> = events
        .iter()
        .map(|ev| match ev {
            Event::Commit(words) => JsonEvent::Commit {
                words: words.iter().map(JsonWord::from).collect(),
            },
            Event::Replace(words) => JsonEvent::Replace {
                words: words.iter().map(JsonWord::from).collect(),
            },
            Event::Partial { open, tail } => JsonEvent::Partial {
                open: open.iter().map(JsonWord::from).collect(),
                tail: tail.iter().map(JsonWord::from).collect(),
            },
            Event::Eou { at, p } => JsonEvent::Eou { at: *at, p: *p },
        })
        .collect();
    serde_json::to_string(&items).unwrap_or_else(|_| "[]".to_string())
}

pub fn serialize_words(words: &[Word]) -> String {
    let items: Vec<JsonWord<'_>> = words.iter().map(JsonWord::from).collect();
    serde_json::to_string(&items).unwrap_or_else(|_| "[]".to_string())
}

/// Pin the current thread to the highest-capacity CPU cluster on Linux/Android.
/// Returns the number of pinned big cores (0 if unknown / not supported).
pub fn pin_to_big_cores() -> usize {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        let mut caps = Vec::new();
        let mut max_cap = 0i32;
        for cpu in 0..128 {
            let path = format!("/sys/devices/system/cpu/cpu{cpu}/cpu_capacity");
            let Ok(text) = std::fs::read_to_string(&path) else {
                break;
            };
            let cap = text.trim().parse::<i32>().unwrap_or(0);
            if cap > max_cap {
                max_cap = cap;
            }
            caps.push(cap);
        }
        if max_cap <= 0 || caps.is_empty() {
            return 0;
        }
        let mut set: libc::cpu_set_t = unsafe { std::mem::zeroed() };
        let mut big = 0usize;
        for (i, &cap) in caps.iter().enumerate() {
            if cap * 10 >= max_cap * 9 {
                unsafe { libc::CPU_SET(i, &mut set) };
                big += 1;
            }
        }
        if big > 0 {
            let rc = unsafe { libc::sched_setaffinity(0, std::mem::size_of::<libc::cpu_set_t>(), &set) };
            if rc == 0 {
                return big;
            }
        }
        0
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        0
    }
}

struct ModelHolder {
    models: Arc<Models>,
}

struct SessionHolder {
    // Declared before `_models` so `session` is dropped first.
    session: Session<'static>,
    _models: Arc<Models>,
}

struct FileHolder {
    // Declared before `_models` so `transcription` is dropped first.
    transcription: Transcription<'static>,
    _models: Arc<Models>,
}

struct LidHolder {
    model: tinyasr::lid::Model,
}

fn load_model_impl(
    asr_path: &str,
    vad_path: &str,
    para_path: Option<&str>,
    threads: usize,
) -> Result<ModelHolder, String> {
    let mut models = Models::load_file(asr_path, vad_path).map_err(|e| e.to_string())?;
    if let Some(p) = para_path.filter(|s| !s.is_empty()) {
        models
            .set_para_file(Some(Path::new(p)))
            .map_err(|e| e.to_string())?;
    }
    if threads > 1 {
        models.set_threads(threads);
    }
    Ok(ModelHolder {
        models: Arc::new(models),
    })
}

fn new_session_impl(
    holder: &ModelHolder,
    lang: &str,
    beam: usize,
    low_cpu: bool,
) -> Result<SessionHolder, String> {
    let arc = Arc::clone(&holder.models);
    let start = Instant::now();
    let opts = Options {
        clock: Some(Box::new(move || start.elapsed().as_secs_f64())),
        beam: if beam == 0 { tinyasr::DEFAULT_BEAM } else { beam },
        low_cpu,
        ..Options::default()
    };
    let models_ref: &'static Models = unsafe { &*(Arc::as_ptr(&arc)) };
    let session = Session::new(models_ref, lang, opts)?;
    Ok(SessionHolder {
        session,
        _models: arc,
    })
}

fn new_file_impl(holder: &ModelHolder, lang: &str, beam: usize) -> Result<FileHolder, String> {
    let arc = Arc::clone(&holder.models);
    let models_ref: &'static Models = unsafe { &*(Arc::as_ptr(&arc)) };
    let b = if beam == 0 { tinyasr::DEFAULT_BEAM } else { beam };
    let transcription = Transcription::new(models_ref, lang, b)?;
    Ok(FileHolder {
        transcription,
        _models: arc,
    })
}

fn load_lid_impl(lid_path: &str, vad_path: Option<&str>, threads: usize) -> Result<LidHolder, String> {
    let mut model = tinyasr::lid::Model::from_file(lid_path).map_err(|e| e.to_string())?;
    if let Some(vp) = vad_path.filter(|s| !s.is_empty()) {
        let vad_bytes = std::fs::read(vp).map_err(|e| format!("vad read failed: {e}"))?;
        model.set_vad(&vad_bytes).map_err(|e| e.to_string())?;
    }
    if threads > 1 {
        model.set_threads(threads);
    }
    Ok(LidHolder { model })
}

#[cfg(feature = "android-jni")]
mod jni_bridge {
    use super::*;
    use jni::objects::{JClass, JFloatArray, JString};
    use jni::sys::{jboolean, jint, jlong, jobjectArray, jstring, JNI_FALSE};
    use jni::JNIEnv;

    fn get_str(env: &mut JNIEnv, s: &JString) -> Option<String> {
        if s.is_null() {
            return None;
        }
        env.get_string(s).ok().map(Into::into)
    }

    fn return_string(env: &JNIEnv, s: &str) -> jstring {
        env.new_string(s)
            .map(|js| js.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeVersion(
        _env: JNIEnv,
        _class: JClass,
    ) -> jint {
        tinyasr::version() as jint
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativePinToBigCores(
        _env: JNIEnv,
        _class: JClass,
    ) -> jint {
        pin_to_big_cores() as jint
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeLoadModel(
        mut env: JNIEnv,
        _class: JClass,
        asr_path: JString,
        vad_path: JString,
        para_path: JString,
        threads: jint,
    ) -> jlong {
        let Some(asr) = get_str(&mut env, &asr_path) else {
            return 0;
        };
        let Some(vad) = get_str(&mut env, &vad_path) else {
            return 0;
        };
        let para = get_str(&mut env, &para_path);
        match load_model_impl(&asr, &vad, para.as_deref(), threads.max(1) as usize) {
            Ok(holder) => Box::into_raw(Box::new(holder)) as jlong,
            Err(_) => 0,
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeFreeModel(
        _env: JNIEnv,
        _class: JClass,
        model_ptr: jlong,
    ) {
        if model_ptr != 0 {
            unsafe {
                drop(Box::from_raw(model_ptr as *mut ModelHolder));
            }
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeModelLanguages(
        mut env: JNIEnv,
        _class: JClass,
        model_ptr: jlong,
    ) -> jobjectArray {
        if model_ptr == 0 {
            return std::ptr::null_mut();
        }
        let holder = unsafe { &*(model_ptr as *const ModelHolder) };
        let langs = holder.models.langs();
        let Ok(str_class) = env.find_class("java/lang/String") else {
            return std::ptr::null_mut();
        };
        let Ok(arr) = env.new_object_array(langs.len() as i32, str_class, JString::default()) else {
            return std::ptr::null_mut();
        };
        for (i, lang) in langs.iter().enumerate() {
            if let Ok(js) = env.new_string(lang) {
                let _ = env.set_object_array_element(&arr, i as i32, js);
            }
        }
        arr.into_raw()
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeChunkMs(
        _env: JNIEnv,
        _class: JClass,
        model_ptr: jlong,
    ) -> jint {
        if model_ptr == 0 {
            return 0;
        }
        let holder = unsafe { &*(model_ptr as *const ModelHolder) };
        holder.models.chunk_ms() as jint
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeSessionNew(
        mut env: JNIEnv,
        _class: JClass,
        model_ptr: jlong,
        lang: JString,
        beam: jint,
        low_cpu: jboolean,
    ) -> jlong {
        if model_ptr == 0 {
            return 0;
        }
        let Some(lang_str) = get_str(&mut env, &lang) else {
            return 0;
        };
        let holder = unsafe { &*(model_ptr as *const ModelHolder) };
        match new_session_impl(holder, &lang_str, beam.max(0) as usize, low_cpu != JNI_FALSE) {
            Ok(session) => Box::into_raw(Box::new(session)) as jlong,
            Err(_) => 0,
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeSessionPush(
        env: JNIEnv,
        _class: JClass,
        session_ptr: jlong,
        pcm: JFloatArray,
        count: jint,
    ) -> jstring {
        if session_ptr == 0 || pcm.is_null() || count <= 0 {
            return return_string(&env, "[]");
        }
        let n = count as usize;
        let mut buf = vec![0.0f32; n];
        if env.get_float_array_region(&pcm, 0, &mut buf).is_err() {
            return return_string(&env, "[]");
        }
        let holder = unsafe { &mut *(session_ptr as *mut SessionHolder) };
        let events = holder.session.push(&buf);
        return_string(&env, &serialize_events(&events))
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeSessionFinish(
        env: JNIEnv,
        _class: JClass,
        session_ptr: jlong,
    ) -> jstring {
        if session_ptr == 0 {
            return return_string(&env, "[]");
        }
        let holder = unsafe { &mut *(session_ptr as *mut SessionHolder) };
        let events = holder.session.finish();
        return_string(&env, &serialize_events(&events))
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeSessionFree(
        _env: JNIEnv,
        _class: JClass,
        session_ptr: jlong,
    ) {
        if session_ptr != 0 {
            unsafe {
                drop(Box::from_raw(session_ptr as *mut SessionHolder));
            }
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeFileNew(
        mut env: JNIEnv,
        _class: JClass,
        model_ptr: jlong,
        lang: JString,
        beam: jint,
    ) -> jlong {
        if model_ptr == 0 {
            return 0;
        }
        let Some(lang_str) = get_str(&mut env, &lang) else {
            return 0;
        };
        let holder = unsafe { &*(model_ptr as *const ModelHolder) };
        match new_file_impl(holder, &lang_str, beam.max(0) as usize) {
            Ok(fh) => Box::into_raw(Box::new(fh)) as jlong,
            Err(_) => 0,
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeFilePush(
        env: JNIEnv,
        _class: JClass,
        file_ptr: jlong,
        pcm: JFloatArray,
        count: jint,
    ) {
        if file_ptr == 0 || pcm.is_null() || count <= 0 {
            return;
        }
        let n = count as usize;
        let mut buf = vec![0.0f32; n];
        if env.get_float_array_region(&pcm, 0, &mut buf).is_err() {
            return;
        }
        let holder = unsafe { &mut *(file_ptr as *mut FileHolder) };
        holder.transcription.push(&buf);
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeFileFinish(
        _env: JNIEnv,
        _class: JClass,
        file_ptr: jlong,
    ) {
        if file_ptr == 0 {
            return;
        }
        let holder = unsafe { &mut *(file_ptr as *mut FileHolder) };
        holder.transcription.finish();
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeFileNext(
        env: JNIEnv,
        _class: JClass,
        file_ptr: jlong,
    ) -> jstring {
        if file_ptr == 0 {
            return std::ptr::null_mut();
        }
        let holder = unsafe { &mut *(file_ptr as *mut FileHolder) };
        match holder.transcription.next() {
            Some(words) => return_string(&env, &serialize_words(&words)),
            None => std::ptr::null_mut(),
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeFileFree(
        _env: JNIEnv,
        _class: JClass,
        file_ptr: jlong,
    ) {
        if file_ptr != 0 {
            unsafe {
                drop(Box::from_raw(file_ptr as *mut FileHolder));
            }
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeLidLoad(
        mut env: JNIEnv,
        _class: JClass,
        lid_path: JString,
        vad_path: JString,
        threads: jint,
    ) -> jlong {
        let Some(lid) = get_str(&mut env, &lid_path) else {
            return 0;
        };
        let vad = get_str(&mut env, &vad_path);
        match load_lid_impl(&lid, vad.as_deref(), threads.max(1) as usize) {
            Ok(holder) => Box::into_raw(Box::new(holder)) as jlong,
            Err(_) => 0,
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeLidDetect(
        mut env: JNIEnv,
        _class: JClass,
        lid_ptr: jlong,
        pcm: JFloatArray,
        count: jint,
        sample_rate: jint,
        candidates: JString,
    ) -> jstring {
        if lid_ptr == 0 || pcm.is_null() || count <= 0 || sample_rate <= 0 {
            return std::ptr::null_mut();
        }
        let n = count as usize;
        let mut buf = vec![0.0f32; n];
        if env.get_float_array_region(&pcm, 0, &mut buf).is_err() {
            return std::ptr::null_mut();
        }
        let sr = sample_rate as u32;
        let audio_16k = if sr == tinyasr::SAMPLE_RATE {
            buf
        } else {
            tinyasr::lid::resample(&buf, sr, tinyasr::SAMPLE_RATE)
        };
        let cand_str = get_str(&mut env, &candidates).unwrap_or_default();
        let cand_vec: Vec<&str> = cand_str
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect();
        let holder = unsafe { &*(lid_ptr as *const LidHolder) };
        match holder.model.detect(&audio_16k, &cand_vec) {
            Some((lang, prob)) => {
                let json = serde_json::json!({ "language": lang, "probability": prob }).to_string();
                return_string(&env, &json)
            }
            None => std::ptr::null_mut(),
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_jp_espresso3389_methings_device_TinyAsrNative_nativeLidFree(
        _env: JNIEnv,
        _class: JClass,
        lid_ptr: jlong,
    ) {
        if lid_ptr != 0 {
            unsafe {
                drop(Box::from_raw(lid_ptr as *mut LidHolder));
            }
        }
    }
}
