//! chibi-runtime の js/frontend.js（Apache-2.0）から、使う分だけを移したもの。
const SPACE: &str = "<sp>";
const EOS: &str = "<eos>";
const ENDS: &str = "。．！？!?…";
const OPENING: &str = "「『（(【〈《“‘";
const CLOSING: &str = "」』）)】〉》\"'”’";
const VOICELESS: [&str; 15] = ["k", "s", "t", "h", "p", "f", "sh", "ch", "ts", "ky", "hy", "py", "fy", "ty", "kw"];
const FRICATIVES: [&str; 6] = ["s", "sh", "h", "f", "hy", "fy"];

fn mark(s: &str) -> bool { matches!(s, "_" | "?" | "!") }
fn last(s: &str) -> bool { mark(s) || s == EOS }
fn special(s: &str) -> bool { matches!(s, "<pad>" | "<bos>" | "<eos>" | "<sp>" | "<unk>") || mark(s) }
fn mora_end(s: &str) -> bool { matches!(s, "a" | "i" | "u" | "e" | "o" | "A" | "I" | "U" | "E" | "O" | "N" | "cl") }

/// 声のモデルに渡す番号。読むものがなければ None
pub fn ids(symbols: &[String], pitch: &[u8], known: &[String], levels: usize) -> Option<(Vec<usize>, Vec<usize>)> {
    let place = |s: &str| known.iter().position(|k| k == s);
    let named: Vec<&str> = symbols.iter().map(|s| if place(s).is_some() { s.as_str() } else { "<unk>" }).collect();
    if !named.iter().any(|s| !special(s) || *s == "<unk>") { return None }
    let out = devoice(&named, pitch).iter().map(|s| place(s).or_else(|| place("<unk>")).unwrap_or(0)).collect();
    Some((out, pitch.iter().map(|&p| if levels != 4 && p == 3 { 2 } else { p as usize }).collect()))
}

struct Mora<'a> { onset: Vec<&'a str>, end: usize, pitch: u8, after: &'a str }

fn devoice(symbols: &[&str], pitch: &[u8]) -> Vec<String> {
    let (mut moras, mut onset): (Vec<Mora>, Vec<&str>) = (vec![], vec![]);
    for (i, &s) in symbols.iter().enumerate() {
        if s == SPACE || last(s) {
            if let Some(m) = moras.last_mut() { if m.after.is_empty() || m.after == SPACE { m.after = s } }
        } else if mora_end(s) {
            moras.push(Mora { onset: std::mem::take(&mut onset), end: i, pitch: pitch[i], after: "" });
        } else if !special(s) {
            onset.push(s);
        }
    }
    let voiceless = |s: Option<&&str>| s.is_some_and(|s| VOICELESS.contains(s));
    let candidate = |m: &Mora| matches!(symbols[m.end], "i" | "u") && voiceless(m.onset.last());
    let can = |k: usize| {
        let m = &moras[k];
        match moras.get(k + 1) {
            Some(n) if !last(m.after) => m.pitch != 3 && symbols[n.end] != "cl" && voiceless(n.onset.first()),
            _ => m.onset.last() == Some(&"s") && symbols[m.end] == "u",
        }
    };
    let (mut done, mut k) = (vec![false; moras.len()], 0);
    while k < moras.len() {
        if !candidate(&moras[k]) || (k > 0 && done[k - 1]) || !can(k) { k += 1; continue }
        if let Some(n) = moras.get(k + 1) {
            if !last(moras[k].after) && n.onset.first().is_some_and(|s| FRICATIVES.contains(s)) && candidate(n) && can(k + 1) {
                done[k + 1] = true;
                k += 2;
                continue;
            }
        }
        done[k] = true;
        k += 1;
    }
    let mut out: Vec<String> = symbols.iter().map(|s| s.to_string()).collect();
    for (m, d) in moras.iter().zip(done) { if d { out[m.end] = out[m.end].to_uppercase() } }
    out
}

fn letters(s: &str) -> bool { s.chars().any(char::is_alphanumeric) }

/// 文に分ける。括弧の中では切らない
pub fn sentences(text: &str) -> Vec<String> {
    let mut parts: Vec<String> = vec![];
    for line in text.split(['\r', '\n']) {
        let chars: Vec<char> = line.split_whitespace().collect::<Vec<_>>().join(" ").chars().collect();
        let (mut current, mut depth, mut ended) = (String::new(), 0, false);
        for (i, &c) in chars.iter().enumerate() {
            if ended && (CLOSING.contains(c) || ENDS.contains(c)) { parts.last_mut().unwrap().push(c); continue }
            ended = false;
            current.push(c);
            let point = c == '．' && i > 0 && chars[i - 1].is_numeric() && chars.get(i + 1).is_some_and(|c| c.is_numeric());
            if OPENING.contains(c) { depth += 1 } else if CLOSING.contains(c) && depth > 0 { depth -= 1 }
            else if ENDS.contains(c) && depth == 0 && !point { parts.push(std::mem::take(&mut current)); ended = true }
        }
        if !current.trim().is_empty() { parts.push(current) }
    }
    let mut out: Vec<String> = vec![];
    for p in parts {
        match out.last_mut() { Some(l) if !letters(&p) => l.push_str(&p), _ => out.push(p) }
    }
    out.iter().filter(|p| letters(p)).map(|p| p.trim().to_string()).collect()
}

/// 終わりの印がなければ「。」を足す
pub fn finished(text: &str) -> String {
    let body = text.trim_end();
    match body.trim_end_matches(|c| CLOSING.contains(c)).chars().last() {
        Some(c) if !ENDS.contains(c) && !"、，,".contains(c) => format!("{body}。"),
        _ => body.to_string(),
    }
}

/// 長すぎる文を、読点か真ん中で分ける
pub fn shorter(text: &str) -> Vec<String> {
    let parts: Vec<String> = text.split_inclusive(['、', '，', ',', '；', ';', '：', ':']).map(String::from).collect();
    if parts.len() > 1 { return parts }
    let chars: Vec<char> = text.chars().collect();
    if chars.len() < 2 { return vec![] }
    let (a, b) = chars.split_at(chars.len().div_ceil(2));
    vec![a.iter().collect(), b.iter().collect()]
}
