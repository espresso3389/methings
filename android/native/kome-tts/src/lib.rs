// SPDX-License-Identifier: Apache-2.0
//! kome-tts (chibi-mini + mame-yomi + words) for Android (JNI) and for browsers (WebAssembly).

pub mod mame_yomi;

use chibi_mini::{accent::polite, sentences, unpack, utter, voice::Voice};
use chibi_yomi::words::Words;
use mame_yomi::MameYomi;
use unicode_normalization::UnicodeNormalization;

pub struct KomeEngine {
    voice: Voice,
    yomi: MameYomi,
    words: Option<Words>,
}

impl KomeEngine {
    pub fn from_compressed(voice_lzma: &[u8], yomi_lzma: &[u8], words_lzma: Option<&[u8]>) -> Result<Self, String> {
        let voice = Voice::open(&unpack(voice_lzma)?)?;
        let yomi = MameYomi::load(&unpack(yomi_lzma)?)?;
        let words = match words_lzma {
            Some(w) if !w.is_empty() => {
                let raw = unpack(w)?;
                let text: String = String::from_utf8_lossy(&raw).nfkc().collect();
                Some(Words::parse(&text)?)
            }
            _ => None,
        };
        Ok(Self { voice, yomi, words })
    }

    /// Split input text into sentences, converting known English words to kana.
    pub fn split_sentences(&self, text: &str) -> Vec<String> {
        let converted = match &self.words {
            Some(w) => text
                .split('\n')
                .map(|line| {
                    let norm: String = line.nfkc().collect();
                    w.find(&norm, &Words::default()).0
                })
                .collect::<Vec<_>>()
                .join("\n"),
            None => text.to_string(),
        };
        sentences(&converted)
            .into_iter()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect()
    }

    /// Get the marked kana reading for a single sentence.
    pub fn reading(&self, sentence: &str) -> String {
        polite(&self.yomi.reading(sentence))
    }

    /// Synthesize a single sentence to 24 kHz 16-bit signed PCM.
    pub fn synthesize_sentence(&self, sentence: &str, speed: f32) -> Result<Vec<i16>, String> {
        let clean = sentence.replace('\n', " ");
        let reading = self.reading(&clean);
        if reading.is_empty() {
            return Ok(Vec::new());
        }
        let nfkc: String = clean.nfkc().collect();
        let pcm = utter(&self.voice, &nfkc, &reading, &[], speed.clamp(0.5, 4.0), 0)?;
        Ok(pcm
            .into_iter()
            .map(|s| (s.clamp(-1.0, 1.0) * 32767.0) as i16)
            .collect())
    }
}

#[cfg(feature = "android-jni")]
mod jni_bridge {
    use super::*;
    use std::sync::{Mutex, OnceLock};
    use jni::objects::{JByteArray, JClass, JString};
    use jni::sys::{jboolean, jfloat, jobjectArray, jshortArray, JNI_FALSE, JNI_TRUE};
    use jni::JNIEnv;

    static ENGINE: OnceLock<Mutex<Option<KomeEngine>>> = OnceLock::new();

    fn slot() -> &'static Mutex<Option<KomeEngine>> {
        ENGINE.get_or_init(|| Mutex::new(None))
    }

    #[no_mangle]
    pub extern "system" fn Java_jp_espresso3389_methings_device_KomeTtsNative_nativeInit(
        env: JNIEnv,
        _class: JClass,
        voice_bytes: JByteArray,
        yomi_bytes: JByteArray,
        words_bytes: JByteArray,
    ) -> jboolean {
        let res = (|| -> Result<(), String> {
            let v = env.convert_byte_array(voice_bytes).map_err(|e| e.to_string())?;
            let y = env.convert_byte_array(yomi_bytes).map_err(|e| e.to_string())?;
            let w = if words_bytes.is_null() {
                None
            } else {
                Some(env.convert_byte_array(words_bytes).map_err(|e| e.to_string())?)
            };
            let engine = KomeEngine::from_compressed(&v, &y, w.as_deref())?;
            let mut guard = slot().lock().map_err(|_| "lock poisoned".to_string())?;
            *guard = Some(engine);
            Ok(())
        })();
        if res.is_ok() { JNI_TRUE } else { JNI_FALSE }
    }

    #[no_mangle]
    pub extern "system" fn Java_jp_espresso3389_methings_device_KomeTtsNative_nativeSplitSentences(
        mut env: JNIEnv,
        _class: JClass,
        text: JString,
    ) -> jobjectArray {
        let input: String = match env.get_string(&text) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let list = {
            let Ok(guard) = slot().lock() else { return std::ptr::null_mut() };
            let Some(engine) = guard.as_ref() else { return std::ptr::null_mut() };
            engine.split_sentences(&input)
        };
        let Ok(str_class) = env.find_class("java/lang/String") else { return std::ptr::null_mut() };
        let Ok(arr) = env.new_object_array(list.len() as i32, str_class, JString::default()) else {
            return std::ptr::null_mut();
        };
        for (i, s) in list.iter().enumerate() {
            if let Ok(js) = env.new_string(s) {
                let _ = env.set_object_array_element(&arr, i as i32, js);
            }
        }
        arr.into_raw()
    }

    #[no_mangle]
    pub extern "system" fn Java_jp_espresso3389_methings_device_KomeTtsNative_nativeSynthesizeSentence(
        mut env: JNIEnv,
        _class: JClass,
        sentence: JString,
        speed: jfloat,
    ) -> jshortArray {
        let input: String = match env.get_string(&sentence) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let pcm = {
            let Ok(guard) = slot().lock() else { return std::ptr::null_mut() };
            let Some(engine) = guard.as_ref() else { return std::ptr::null_mut() };
            match engine.synthesize_sentence(&input, speed) {
                Ok(p) => p,
                Err(_) => return std::ptr::null_mut(),
            }
        };
        let Ok(arr) = env.new_short_array(pcm.len() as i32) else { return std::ptr::null_mut() };
        if env.set_short_array_region(&arr, 0, &pcm).is_err() {
            return std::ptr::null_mut();
        }
        arr.into_raw()
    }
}

/// Plain exports for a page's worker. Results are left in one buffer, read with kome_out / kome_out_len (bytes).
#[cfg(target_arch = "wasm32")]
mod web {
    use super::*;
    use std::cell::RefCell;

    thread_local! {
        static ENGINE: RefCell<Option<KomeEngine>> = const { RefCell::new(None) };
        static OUT: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) };
    }

    #[no_mangle]
    pub extern "C" fn kome_alloc(n: usize) -> *mut u8 {
        Box::into_raw(vec![0u8; n].into_boxed_slice()).cast()
    }

    /// # Safety
    /// p came from kome_alloc(n) and is not used again.
    unsafe fn take(p: *mut u8, n: usize) -> Vec<u8> {
        Box::from_raw(std::ptr::slice_from_raw_parts_mut(p, n)).into_vec()
    }

    /// # Safety
    /// Each pair came from kome_alloc; they are freed here.
    #[no_mangle]
    pub unsafe extern "C" fn kome_init(v: *mut u8, vn: usize, y: *mut u8, yn: usize, w: *mut u8, wn: usize) -> i32 {
        let (v, y, w) = (take(v, vn), take(y, yn), take(w, wn));
        match KomeEngine::from_compressed(&v, &y, Some(&w)) {
            Ok(engine) => {
                ENGINE.with(|slot| *slot.borrow_mut() = Some(engine));
                1
            }
            Err(_) => 0,
        }
    }

    fn with_text(text: Vec<u8>, run: impl FnOnce(&KomeEngine, &str) -> Option<Vec<u8>>) -> i32 {
        let text = String::from_utf8_lossy(&text);
        let out = ENGINE.with(|slot| slot.borrow().as_ref().and_then(|engine| run(engine, &text)));
        let ok = out.is_some();
        OUT.with(|slot| *slot.borrow_mut() = out.unwrap_or_default());
        ok as i32
    }

    /// The sentences of a UTF-8 text, as a JSON array.
    ///
    /// # Safety
    /// (p, n) came from kome_alloc; it is freed here.
    #[no_mangle]
    pub unsafe extern "C" fn kome_split(p: *mut u8, n: usize) -> i32 {
        with_text(take(p, n), |engine, text| serde_json::to_vec(&engine.split_sentences(text)).ok())
    }

    /// One sentence as 24 kHz 16-bit little-endian mono samples.
    ///
    /// # Safety
    /// (p, n) came from kome_alloc; it is freed here.
    #[no_mangle]
    pub unsafe extern "C" fn kome_speak(p: *mut u8, n: usize, speed: f32) -> i32 {
        with_text(take(p, n), |engine, text| {
            let pcm = engine.synthesize_sentence(text, speed).ok()?;
            Some(pcm.into_iter().flat_map(i16::to_le_bytes).collect())
        })
    }

    #[no_mangle]
    pub extern "C" fn kome_out() -> *const u8 {
        OUT.with(|slot| slot.borrow().as_ptr())
    }

    #[no_mangle]
    pub extern "C" fn kome_out_len() -> usize {
        OUT.with(|slot| slot.borrow().len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn synthesizes_japanese_sentences() {
        let assets = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../app/src/main/assets/kome");
        let voice = std::fs::read(assets.join("voice.lzma")).expect("voice.lzma");
        let yomi = std::fs::read(assets.join("mame-yomi.lzma")).expect("mame-yomi.lzma");
        let words = std::fs::read(assets.join("words.lzma")).expect("words.lzma");

        let engine = KomeEngine::from_compressed(&voice, &yomi, Some(&words)).expect("init");
        let sents = engine.split_sentences("こんにちは。今日は4月20日、10時30分です。APIテスト。");
        assert!(!sents.is_empty());
        for s in &sents {
            let r = engine.reading(s);
            assert!(!r.is_empty(), "empty reading for {s}");
            let pcm = engine.synthesize_sentence(s, 1.0).expect("synth");
            assert!(pcm.len() > 2400, "too short pcm ({}) for {s} ({r})", pcm.len());
        }
    }
}
