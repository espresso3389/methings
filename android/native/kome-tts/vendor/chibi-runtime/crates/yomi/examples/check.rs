//! Compares the native build with the stages of chibi-yomi's Reader that reference/yomi/dump.py writes, on the prepared
//! texts PyTorch read, and prints for each stage the largest difference and the largest value, and how many sentences
//! give exactly PyTorch's prepared text and spans of words, ids, kana, tokens, long morae and layer 1, with the first that do not.
//!
//!   cargo run --release -p chibi-yomi --example check-yomi -- <model.gguf> <dump folder>
//!
//! The moras and the accent head are compared only where the kana are PyTorch's, since their lengths follow the kana.
//! long compares the answer of every mora, also of those layer 1 leaves as they are (all but a ウ after an o and an イ
//! after an e), so a quantized file differs there far more often than in layer 1.
use std::path::Path;

use chibi_core::npy;
use chibi_yomi::layer1::layer1;
use chibi_yomi::model::Model;
use chibi_yomi::words::{Span, Words};
use serde_json::Value;

/// How many examples of each disagreement are printed.
const SHOWN: usize = 5;

/// The largest |runtime - PyTorch| of a stage and the largest |PyTorch|.
#[derive(Default)]
struct Diff {
    worst: f64,
    scale: f64,
    values: usize,
}

impl Diff {
    fn add(&mut self, runtime: impl Iterator<Item = f64>, reference: &[f64]) {
        for (a, &b) in runtime.zip(reference) {
            self.worst = self.worst.max((a - b).abs());
            self.scale = self.scale.max(b.abs());
            self.values += 1;
        }
    }
}

/// The sentences whose output is PyTorch's, of those compared, and the first that are not.
#[derive(Default)]
struct Count {
    same: usize,
    of: usize,
    shown: Vec<String>,
}

impl Count {
    /// `outputs` gives PyTorch's output and the runtime's as text, for an example.
    fn add(&mut self, same: bool, sentence: &str, outputs: impl FnOnce() -> (String, String)) {
        self.of += 1;
        if same {
            self.same += 1;
        } else if self.shown.len() < SHOWN {
            let (theirs, ours) = outputs();
            let first = theirs.chars().zip(ours.chars()).take_while(|(a, b)| a == b).count();
            let from = first.saturating_sub(20);
            self.shown.push(format!("{}\n    PyTorch  {}\n    runtime  {}", cut(sentence, 0), cut(&theirs, from),
                                    cut(&ours, from)));
        }
    }
}

/// 70 characters of `s` from `from`, with … where it is cut.
fn cut(s: &str, from: usize) -> String {
    let n = s.chars().count();
    let to = n.min(from + 70);
    let part: String = s.chars().skip(from).take(to.saturating_sub(from)).collect();
    format!("{}{part}{}", if from > 0 { "…" } else { "" }, if to < n { "…" } else { "" })
}

/// Layer 1 as each symbol followed by its pitch.
fn layer_text<S: AsRef<str>>(symbols: &[S], pitch: &[u8]) -> String {
    symbols.iter().zip(pitch).map(|(s, p)| format!("{}{p}", s.as_ref())).collect::<Vec<_>>().join(" ")
}

fn bits(long: &[bool]) -> String {
    long.iter().map(|&b| if b { '1' } else { '0' }).collect()
}

/// The log-softmax of each row of `width` logits, in f64.
fn log_softmax(logits: &[f32], width: usize) -> impl Iterator<Item = f64> + '_ {
    logits.chunks_exact(width).flat_map(|row| {
        let top = row.iter().fold(f32::NEG_INFINITY, |a, &b| a.max(b)) as f64;
        let total = top + row.iter().map(|&v| (v as f64 - top).exp()).sum::<f64>().ln();
        row.iter().map(move |&v| v as f64 - total)
    })
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let folder = Path::new(&args[2]);
    let meta: Value = serde_json::from_str(&std::fs::read_to_string(folder.join("meta.json")).expect("read meta.json"))
        .expect("parse meta.json");
    let bytes = chibi_core::memory::leak_aligned(&std::fs::read(&args[1]).expect("read the GGUF"));
    let file = chibi_core::gguf::read(bytes).expect("read the GGUF");
    let ours = file.str("chibi.checkpoint.sha256").expect("the GGUF's checkpoint");
    let theirs = &meta["checkpoint"]["sha256"];
    if theirs.as_str() != Some(ours) {
        eprintln!("{} was converted from the checkpoint {ours}, the dump made with {theirs}", args[1]);
        std::process::exit(1);
    }
    let model = Model::new(&file).expect("load the model");
    let mut words = Words::default();
    if let Some(name) = meta["words"]["file"].as_str() {
        let tsv = std::fs::read_to_string(folder.join(name)).expect("read the dictionary");
        words = Words::parse(&tsv).expect("load the dictionary");
    }
    let array = |name: &str| npy::read(&folder.join(format!("{name}.npy"))).unwrap_or_else(|e| panic!("{e}"));
    let (char_offsets, mora_offsets) = (array("char_offsets").usizes(), array("mora_offsets").usizes());
    let (char_ids, mora_ids) = (array("char_ids").usizes(), array("mora_ids").usizes());
    let (encoded, log_probs) = (array("encoded"), array("log_probs"));
    let heads = [array("fall"), array("boundary"), array("long")];
    let (d, tokens, k) = (encoded.shape[1], log_probs.shape[1], meta["k"].as_u64().unwrap() as usize);
    let sentences = meta["sentences"].as_array().unwrap();

    let [mut prepared, mut chars, mut kana, mut moras, mut readings, mut longs, mut layer] = <[Count; 7]>::default();
    let [mut x, mut logits] = <[Diff; 2]>::default();
    let mut accent = <[Diff; 3]>::default();
    for (i, s) in sentences.iter().enumerate() {
        let text = s["prepared"].as_str().unwrap();
        let mut given = Words::default();
        for pair in s["words"].as_array().unwrap() {
            given.add(pair[0].as_str().unwrap(), pair[1].as_str().unwrap()).expect("a word given with a sentence");
        }
        let spans: Vec<Span> = s["spans"].as_array().unwrap().iter().map(|v| {
            let int = |i: usize| v[i].as_u64().map(|n| n as usize);
            Span { start: int(0).unwrap(), end: int(1).unwrap(), kana: v[2].as_str().unwrap().into(), accent: int(3) }
        }).collect();
        let found = words.find(s["normalized"].as_str().unwrap(), &given);
        prepared.add(found.0 == text && found.1 == spans, text, || (format!("{text} {spans:?}"), format!("{} {:?}", found.0, found.1)));
        let refused = s["error"]["in"] == "char_ids";
        let st = match model.stages(text, &spans) {
            Ok(st) if !refused => st,
            result => {
                let same = refused && result.is_err();
                let outputs = || (s["error"].to_string(), result.as_ref().err().map_or("read it".into(), String::clone));
                kana.add(same, text, outputs);
                readings.add(same, text, outputs);
                layer.add(same, text, outputs);
                continue;
            }
        };
        let (c, m) = (char_offsets[i]..char_offsets[i + 1], mora_offsets[i]..mora_offsets[i + 1]);
        let same_chars = st.chars == char_ids[c.clone()];
        chars.add(same_chars, text, || (format!("{:?}", &char_ids[c.clone()]), format!("{:?}", st.chars)));
        if same_chars {
            x.add(st.encoded.iter().map(|&v| v as f64), &encoded.values[c.start * d..c.end * d]);
            logits.add(log_softmax(&st.logits, tokens), &log_probs.values[c.start * k * tokens..c.end * k * tokens]);
        }
        let want = s["kana"].as_str().unwrap();
        kana.add(st.reading == want, text, || (want.to_string(), st.reading.clone()));
        if st.reading == want {
            let same_moras = st.mora_ids == mora_ids[m.clone()];
            moras.add(same_moras, text, || (format!("{:?}", &mora_ids[m.clone()]), format!("{:?}", st.mora_ids)));
            if same_moras {
                for ((diff, ours), theirs) in accent.iter_mut().zip([&st.fall, &st.boundary, &st.long]).zip(&heads) {
                    let width = theirs.shape[1];
                    diff.add(ours.iter().map(|&v| v as f64), &theirs.values[m.start * width..m.end * width]);
                }
            }
        }
        let out = model.output(st);
        let want = s["tokens"].as_str().unwrap();
        readings.add(out.tokens == want, text, || (want.to_string(), out.tokens.clone()));
        let want: Vec<bool> = s["long"].as_array().unwrap().iter().map(|v| v.as_bool().unwrap()).collect();
        longs.add(out.long == want, text, || (bits(&want), bits(&out.long)));
        let symbols: Vec<&str> = s["symbols"].as_array().unwrap().iter().map(|x| x.as_str().unwrap()).collect();
        let pitch: Vec<u8> = s["pitch"].as_array().unwrap().iter().map(|p| p.as_u64().unwrap() as u8).collect();
        let refused = s["error"]["in"] == "layer1";
        let theirs = || if refused { s["error"].to_string() } else { layer_text(&symbols, &pitch) };
        match layer1(text, &out.tokens, &out.long) {
            Ok(l) => {
                let same = !refused && l.symbols == symbols && l.pitch == pitch;
                layer.add(same, text, || (theirs(), layer_text(&l.symbols, &l.pitch)));
            }
            Err(e) => layer.add(refused, text, || (theirs(), e)),
        }
    }

    println!("{}: {} sentences, {} words in the dictionary", args[1], sentences.len(), meta["words"]["count"]);
    println!("{:<10} {:>12} {:>12} {:>10}", "stage", "max |diff|", "max |value|", "values");
    for (name, diff) in [("encoded", &x), ("log_probs", &logits), ("fall", &accent[0]), ("boundary", &accent[1]),
                         ("long", &accent[2])] {
        println!("{name:<10} {:>12.3e} {:>12.3e} {:>10}", diff.worst, diff.scale, diff.values);
    }
    let counts = [("prepared", &prepared), ("char_ids", &chars), ("kana", &kana), ("mora_ids", &moras),
                  ("tokens", &readings), ("long", &longs), ("layer1", &layer)];
    for (name, count) in counts {
        println!("{name:<10} {:>6} of {:>6} the same as PyTorch", count.same, count.of);
    }
    for (name, count) in counts {
        for example in &count.shown {
            println!("{name} differs: {example}");
        }
    }
}
