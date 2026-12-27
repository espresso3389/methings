// SPDX-License-Identifier: Apache-2.0
// Faithful Rust port of mame-yomi.js + marks() from kome-tts standalone.

use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

use fancy_regex::Regex;
use serde_json::Value;
use unicode_normalization::UnicodeNormalization;

const TPL: [(isize, isize); 12] = [
    (0, 1), (1, 0), (1, 1), (0, 2), (2, 0), (1, 2),
    (2, 1), (0, 3), (3, 0), (2, 2), (1, 3), (3, 1),
];

const LET: [&str; 26] = [
    "エー", "ビー", "シー", "ディー", "イー", "エフ", "ジー", "エイチ", "アイ", "ジェー",
    "ケー", "エル", "エム", "エヌ", "オー", "ピー", "キュー", "アール", "エス", "ティー",
    "ユー", "ブイ", "ダブリュー", "エックス", "ワイ", "ゼット",
];

fn is_kanji(c: char) -> bool {
    ('\u{4e00}'..='\u{9fff}').contains(&c)
}

fn kana_table() -> Vec<char> {
    let mut k = Vec::with_capacity(92);
    k.push('\0');
    for code in 0x30a1u32..=0x30fau32 {
        k.push(char::from_u32(code).unwrap());
    }
    k.push('ー');
    k
}

fn four(mut n: u64) -> String {
    const D: [char; 10] = ['〇', '一', '二', '三', '四', '五', '六', '七', '八', '九'];
    let mut o = String::new();
    for (u, k) in [(1000, "千"), (100, "百"), (10, "十"), (1, "")] {
        let d = (n / u) as usize;
        n %= u;
        if d != 0 {
            if !(d == 1 && !k.is_empty()) {
                o.push(D[d]);
            }
            o.push_str(k);
        }
    }
    o
}

fn each(s: &str) -> String {
    const DZ: [char; 10] = ['零', '一', '二', '三', '四', '五', '六', '七', '八', '九'];
    s.chars()
        .filter_map(|c| c.to_digit(10).map(|d| DZ[d as usize]))
        .collect()
}

fn num(s: &str) -> String {
    if s.len() > 16 || (s.len() > 1 && s.starts_with('0')) {
        return each(s);
    }
    let Ok(mut n) = s.parse::<u128>() else {
        return each(s);
    };
    if n == 0 {
        return "零".to_string();
    }
    let mut ps = Vec::new();
    while n > 0 {
        ps.push((n % 10000) as u64);
        n /= 10000;
    }
    let units = ["", "万", "億", "兆"];
    let mut o = String::new();
    for k in (0..ps.len()).rev() {
        if ps[k] != 0 {
            if k > 0 && ps[k] == 1000 {
                o.push_str("一千");
            } else {
                o.push_str(&four(ps[k]));
            }
            o.push_str(units[k]);
        }
    }
    o
}

struct Regexes {
    frac: Regex,
    eq: Regex,
    op: Regex,
    minus_eq: Regex,
    negative: Regex,
    fahrenheit: Regex,
    degree: Regex,
    digit_space: Regex,
    phone: Regex,
    decimal: Regex,
    number: Regex,
    repeat_kanji: Regex,
    pun: Regex,
    date: Regex,
    minute: Regex,
    ratio: Regex,
    other: Regex,
    idiom: Regex,
    ten: Regex,
    words: Regex,
    digits4: Regex,
    may: Regex,
    hour: Regex,
    dot_day: Regex,
    frac_after: Regex,
    gofu_after: Regex,
    before_min: Regex,
    ni_au: Regex,
}

fn rx() -> &'static Regexes {
    static RX: OnceLock<Regexes> = OnceLock::new();
    RX.get_or_init(|| {
        let k = "一二三四五六七八九";
        let r = |pat: &str| Regex::new(&pat.replace('#', k)).unwrap();
        Regexes {
            frac: Regex::new(r"(?<![0-9./⁄-])([1-9])[/⁄]([2-9]|10)(?![0-9/⁄-]|\.[0-9]| *\(|から|まで|発売|締)").unwrap(),
            eq: Regex::new(r"(?<=[0-9]) *= *([-−]?)(?=[0-9])").unwrap(),
            op: Regex::new(r"(?<=[0-9]) *([+×÷]) *(?=[0-9])").unwrap(),
            minus_eq: Regex::new(r"(?<=[0-9]) *[-−] *(?=[0-9.]+イコール)").unwrap(),
            negative: Regex::new(r"(^|[\s(「『【〈《、。,:=〜~ぁ-ゖ])[-−](?=[0-9])(?![0-9]+-[0-9])").unwrap(),
            fahrenheit: Regex::new(r"(?:マイナス)?[0-9][0-9.,]* *° *F(?![A-Za-z])").unwrap(),
            degree: Regex::new(r"° *[CF](?![A-Za-z])|([0-9] *)°").unwrap(),
            digit_space: Regex::new(r"(?<=\d) +(?=\D)|(?<=\D) +(?=\d)").unwrap(),
            phone: Regex::new(r"(?<![0-9])0[0-9]*(?:-[0-9]+)+").unwrap(),
            decimal: Regex::new(r"(?<=[0-9])\.(?=[0-9])").unwrap(),
            number: Regex::new(r"[0-9]{1,3}(?:,[0-9]{3})+(?![0-9])|[0-9]+").unwrap(),
            repeat_kanji: Regex::new(r"([一-鿿])々+").unwrap(),
            pun: Regex::new(r"[^\p{L}\p{N}_ー々%\u{e001}]+").unwrap(),
            date: r(r"(?<![〇零#十百千万点第])([二三]?十)?([#])?日(?!本|月(?!曜))"),
            minute: r(r"(?<![〇零#十百千万])((?:[#]?千)?(?:[#]?百)?(?:[#]?十)?[#]?)分"),
            ratio: r(r"(?:[割寸腹村][#]分|度.分|五分五分)$"),
            other: Regex::new(r"^(?:[割咲刈粥丈袖目裂母類野岐散析担布位冊隊厘通]|子(?!供)|音符|休符|どおり|五分(?!間|後|前))").unwrap(),
            idiom: r(r"^(?:の[計魂星理]|し(?!か)|する|すれ|され|[#十](?![#十]*秒))"),
            ten: Regex::new(r"^(?:間|後|前|以内|毎|ごと|おき(?!を)|遅れ)").unwrap(),
            words: Regex::new(r"(?<=新)入(?=社員)|(?<=飲み)会(?![うっわいえお])|(?<=歩道)橋").unwrap(),
            digits4: r(r"[零〇#]{4,}"),
            may: r(r"(?<!十)五(?=月[#十]+日)"),
            hour: Regex::new(r"(?<=[二三四五六七八九十])時|(?<=十一)時").unwrap(),
            dot_day: r(r"(?<=点[#])日"),
            frac_after: r(r"^の[#十百千万]"),
            gofu_after: Regex::new(r"^五分[間後前]").unwrap(),
            before_min: Regex::new(r"(?:あと|約|数|わずか)$").unwrap(),
            ni_au: Regex::new(r"^に[合あ]").unwrap(),
        }
    })
}

fn replace_all_fn(re: &Regex, text: &str, mut f: impl FnMut(&fancy_regex::Captures<'_>, &str) -> String) -> String {
    let mut out = String::with_capacity(text.len());
    let mut last = 0;
    for cap in re.captures_iter(text).flatten() {
        let m = cap.get(0).unwrap();
        out.push_str(&text[last..m.start()]);
        out.push_str(&f(&cap, text));
        last = m.end();
    }
    out.push_str(&text[last..]);
    out
}

fn formula(t: &str) -> String {
    let r = rx();
    let t = replace_all_fn(&r.frac, t, |cap, _| {
        let a: u32 = cap[1].parse().unwrap_or(0);
        let b: u32 = cap[2].parse().unwrap_or(0);
        if a < b {
            format!("{b}分の{a}")
        } else {
            cap[0].to_string()
        }
    });
    let t = replace_all_fn(&r.eq, &t, |cap, _| {
        if cap[1].is_empty() {
            "イコール".to_string()
        } else {
            "イコールマイナス".to_string()
        }
    });
    let t = replace_all_fn(&r.op, &t, |cap, _| match &cap[1] {
        "+" => "プラス",
        "×" => "カケル",
        "÷" => "ワル",
        s => s,
    }.to_string());
    r.minus_eq.replace_all(&t, "マイナス").into_owned()
}

pub(crate) fn norm(input: &str) -> String {
    let r = rx();
    let mut t: String = input.nfkc().map(|c| match c {
        '\u{e000}' | '\u{e001}' => ' ',
        '𠮷' => '吉',
        '髙' => '高',
        '﨑' => '崎',
        _ => c,
    }).collect();
    t = formula(&t);
    t = replace_all_fn(&r.negative, &t, |cap, _| format!("{}マイナス", &cap[1]));
    t = replace_all_fn(&r.fahrenheit, &t, |cap, _| format!("華氏{}", &cap[0]));
    t = replace_all_fn(&r.degree, &t, |cap, _| {
        match cap.get(1) {
            Some(prefix) => format!("{}度", prefix.as_str()),
            None => "度".to_string(),
        }
    });
    t = r.digit_space.replace_all(&t, "").into_owned();
    t = replace_all_fn(&r.phone, &t, |cap, _| each(&cap[0].replace('-', "")));
    t = r.decimal.replace_all(&t, "\u{e000}").into_owned();
    let t_snap = t.clone();
    t = replace_all_fn(&r.number, &t_snap, |cap, full| {
        let m = cap.get(0).unwrap();
        let s = m.as_str().replace(',', "");
        let prev_is_dot = full[..m.start()].chars().next_back() == Some('\u{e000}');
        let next_is_fun = full[m.end()..].chars().next() == Some('分');
        let mut res = if prev_is_dot { each(&s) } else { num(&s) };
        if next_is_fun {
            res.push('\u{e001}');
        }
        res
    });
    t = t.replace('\u{e000}', "点").replace([' ', '\u{3000}'], "");
    replace_all_fn(&r.repeat_kanji, &t, |cap, _| {
        let m = cap.get(0).unwrap().as_str();
        let first = m.chars().next().unwrap();
        let count = m.chars().count();
        std::iter::repeat_n(first, count).collect()
    })
}

#[derive(Clone, Debug)]
struct OutEntry {
    c: char,
    r: String,
    head: Option<usize>,
    fall: Option<usize>,
}

fn num_kanji(c: char) -> Option<&'static str> {
    match c {
        '一' => Some("イチ"),
        '二' => Some("ニ"),
        '三' => Some("サン"),
        '四' => Some("ヨン"),
        '五' => Some("ゴ"),
        '六' => Some("ロク"),
        '七' => Some("ナナ"),
        '八' => Some("ハチ"),
        '九' => Some("キュウ"),
        '十' => Some("ジュウ"),
        _ => None,
    }
}

fn day_kanji(c: char) -> Option<&'static str> {
    match c {
        '二' => Some("フツ"),
        '三' => Some("ミッ"),
        '四' => Some("ヨッ"),
        '五' => Some("イツ"),
        '六' => Some("ムイ"),
        '七' => Some("ナノ"),
        '八' => Some("ヨウ"),
        '九' => Some("ココノ"),
        '十' => Some("トオ"),
        _ => None,
    }
}

fn fun_kanji(c: char) -> Option<&'static str> {
    match c {
        '一' => Some("イッ"),
        '六' => Some("ロッ"),
        '八' => Some("ハッ"),
        '十' => Some("ジュッ"),
        '百' => Some("ヒャッ"),
        _ => None,
    }
}

fn calendar(out: &mut [OutEntry], arabic: &HashSet<usize>) {
    let r = rx();
    let chars: Vec<char> = out.iter().map(|e| e.c).collect();
    let s: String = chars.iter().collect();
    // Map byte offset -> char index
    let mut byte_to_char = vec![0usize; s.len() + 1];
    for (ci, (bi, ch)) in s.char_indices().enumerate() {
        byte_to_char[bi] = ci;
        byte_to_char[bi + ch.len_utf8()] = ci + 1;
    }

    for m in r.words.find_iter(&s).flatten() {
        let i = byte_to_char[m.start()];
        out[i].r = match m.as_str() {
            "入" => "ニュウ",
            "会" => "カイ",
            "橋" => "キョウ",
            _ => continue,
        }.to_string();
    }

    let set = |out: &mut [OutEntry], i: usize, reading: &str, fall: usize| {
        if out[i].r == reading {
            return;
        }
        out[i].r = reading.to_string();
        if out[i].fall.is_some() {
            out[i].fall = Some(fall);
            if num_kanji(out[i].c).is_none() {
                out[i].head = Some(0);
            }
        }
    };

    let plain = |out: &mut [OutEntry], i: usize, n: usize| {
        for k in 0..n {
            if let Some(nk) = num_kanji(chars[i + k]) {
                set(out, i + k, nk, 0);
            }
        }
    };

    for cap in r.date.captures_iter(&s).flatten() {
        let m = cap.get(0).unwrap();
        let i = byte_to_char[m.start()];
        let m_len = m.as_str().chars().count();
        let ten = cap.get(1).map(|x| x.as_str()).unwrap_or("");
        let one = cap.get(2).map(|x| x.as_str()).unwrap_or("");
        let day = i + m_len - 1;
        if chars.get(day + 1) == Some(&'間') {
            let after_kan: String = chars.get(day + 2..).unwrap_or(&[]).iter().collect();
            if !r.ni_au.is_match(&after_kan).unwrap_or(false) {
                set(out, day + 1, "カン", 0);
            }
        }
        if m.as_str() == "日" || m.as_str() == "一日" {
            continue;
        }
        if m.as_str() == "二十日" {
            set(out, i, "ハツ", 0);
            set(out, i + 1, "", 0);
            set(out, day, "カ", 0);
            continue;
        }
        if one == "四" || ten.is_empty() || m.as_str() == "十日" {
            plain(out, i, m_len - 2);
            if let Some(dk) = day_kanji(chars[day - 1]) {
                set(out, day - 1, dk, 0);
            }
            set(out, day, "カ", 0);
            continue;
        }
        plain(out, i, m_len - 1);
        if one == "七" {
            set(out, day - 1, "シチ", 2);
        }
        if one == "九" {
            set(out, day - 1, "ク", 1);
        }
        set(out, day, "ニチ", 0);
    }

    for m in r.digits4.find_iter(&s).flatten() {
        let i = byte_to_char[m.start()];
        for (k, ch) in m.as_str().chars().enumerate() {
            if matches!(ch, '一' | '四' | '七' | '九') {
                if let Some(nk) = num_kanji(ch) {
                    set(out, i + k, nk, 0);
                }
            }
        }
    }

    for m in r.may.find_iter(&s).flatten() {
        set(out, byte_to_char[m.start()], "ゴ", 1);
    }

    for m in r.hour.find_iter(&s).flatten() {
        let i = byte_to_char[m.start()];
        if out[i].r == "トキ" {
            set(out, i, "ジ", 1);
        }
        if i > 0 {
            match chars[i - 1] {
                '七' => set(out, i - 1, "シチ", 2),
                '九' => set(out, i - 1, "ク", 1),
                '四' => set(out, i - 1, "ヨ", 1),
                _ => {}
            }
        }
    }

    for m in r.dot_day.find_iter(&s).flatten() {
        let i = byte_to_char[m.start()];
        plain(out, i - 1, 1);
        set(out, i, "ニチ", 0);
    }

    for cap in r.minute.captures_iter(&s).flatten() {
        let m = cap.get(0).unwrap();
        let n_str = cap.get(1).map(|x| x.as_str()).unwrap_or("");
        if n_str.is_empty() {
            continue;
        }
        let i = byte_to_char[m.start()];
        let n_len = n_str.chars().count();
        let at = i + n_len;
        let last = n_str.chars().next_back().unwrap();
        let before: String = chars[i.saturating_sub(3)..i].iter().collect();
        let after: String = chars.get(at + 1..).unwrap_or(&[]).iter().collect();
        let clock = before.ends_with('時');

        if !clock && r.frac_after.is_match(&after).unwrap_or(false) {
            plain(out, i, n_len);
            set(out, at, "ブン", 0);
            continue;
        }
        let before_m = format!("{before}{}", m.as_str());
        if !clock && r.ratio.is_match(&before_m).unwrap_or(false) {
            plain(out, i, n_len);
            set(out, at, "ブ", 0);
            continue;
        }
        if !clock && m.as_str() == "五分" && after.starts_with("五分") && !r.gofu_after.is_match(&after).unwrap_or(false) {
            set(out, at, "ブ", 0);
            continue;
        }
        if !clock && r.other.is_match(&after).unwrap_or(false) {
            continue;
        }
        let n_in_1510 = matches!(n_str, "一" | "五" | "十");
        if !clock
            && !arabic.contains(&at)
            && (r.idiom.is_match(&after).unwrap_or(false)
                || (n_in_1510
                    && !r.ten.is_match(&after).unwrap_or(false)
                    && !r.before_min.is_match(&before).unwrap_or(false)
                    && (n_str == "十" || !before.is_empty() || !after.is_empty())))
        {
            continue;
        }
        plain(out, i, n_len - 1);
        let last_r = fun_kanji(last)
            .or_else(|| num_kanji(last))
            .map(str::to_string)
            .unwrap_or_else(|| out[at - 1].r.clone());
        set(out, at - 1, &last_r, if last == '七' { 2 } else { 1 });
        set(out, at, if matches!(last, '二' | '五' | '七' | '九') { "フン" } else { "プン" }, 0);
        if after.starts_with('間') {
            set(out, at + 1, "カン", 0);
        }
    }
}

const M64: u64 = 0x9E37_79B9_7F4A_7C15;

fn mix(mut h: u64) -> u64 {
    h ^= h >> 29;
    h = h.wrapping_mul(0xBF58_476D_1CE4_E5B9);
    h ^ (h >> 32)
}

fn unpack_bits(b: &[u8], n: usize, k: usize) -> Vec<u32> {
    let mut o = vec![0u32; n];
    let mask = (1u32 << k) - 1;
    for i in 0..n {
        let p = i * k;
        let q = p >> 3;
        let v = (b[q] as u32)
            | ((b[q + 1] as u32) << 8)
            | ((b[q + 2] as u32) << 16)
            | ((b[q + 3] as u32) << 24);
        o[i] = (v >> (p & 7)) & mask;
    }
    o
}

fn f16_slice(b: &[u8]) -> Vec<f32> {
    let n = b.len() / 2;
    let mut r = Vec::with_capacity(n);
    for i in 0..n {
        let x = u16::from_le_bytes([b[i * 2], b[i * 2 + 1]]);
        let e = ((x >> 10) & 31) as i32;
        let f = (x & 1023) as f32;
        let sign = if (x >> 15) != 0 { -1.0f32 } else { 1.0f32 };
        let val = if e != 0 {
            2.0f32.powi(e - 15) * (1.0 + f / 1024.0)
        } else {
            2.0f32.powi(-14) * (f / 1024.0)
        };
        r.push(sign * val);
    }
    r
}

fn rn(x: &[f32], d: usize) -> Vec<f32> {
    let mut o = vec![0f32; x.len()];
    for i in (0..x.len()).step_by(d) {
        let mut s = 0f32;
        for j in 0..d {
            let v = x[i + j];
            s += v * v;
        }
        let inv = 1.0 / (s / d as f32 + 1.2e-7).sqrt();
        for j in 0..d {
            o[i + j] = x[i + j] * inv;
        }
    }
    o
}

fn matmul(a: &[f32], n: usize, k: usize, b: &[f32], m: usize) -> Vec<f32> {
    let mut o = vec![0f32; n * m];
    for i in 0..n {
        let p = i * m;
        for j in 0..k {
            let x = a[i * k + j];
            if x != 0.0 {
                let q = j * m;
                let dst = &mut o[p..p + m];
                let src = &b[q..q + m];
                for l in 0..m {
                    dst[l] += x * src[l];
                }
            }
        }
    }
    o
}

struct CharEntry {
    id: u32,
    r: Vec<String>,
    p: usize,
}

struct Block {
    dw: Vec<f32>,
    w1: Vec<f32>,
    w2: Vec<f32>,
}

struct MemCfg {
    seed: u64,
    seg: u64,
    cnt: u64,
    fp: u32,
    data: Vec<u32>,
}

pub struct MameYomi {
    de: usize,
    d: usize,
    do_: usize,
    dx: usize,
    loops: usize,
    th: f32,
    ab: Vec<f32>,
    chars: HashMap<char, CharEntry>,
    emb: Vec<f32>,
    up: Vec<f32>,
    pe: Vec<f32>,
    out: Vec<f32>,
    acc: Option<Vec<f32>>,
    w: Vec<Block>,
    g: Vec<f32>,
    b: Vec<f32>,
    bias: Vec<f32>,
    mem: Option<MemCfg>,
}

impl MameYomi {
    pub fn load(raw: &[u8]) -> Result<Self, String> {
        let mut secs: HashMap<String, (Vec<u8>, usize)> = HashMap::new();
        let mut i = 0usize;
        while i < raw.len() {
            let n = raw[i] as usize;
            let k = std::str::from_utf8(&raw[i + 1..i + 1 + n])
                .map_err(|e| e.to_string())?
                .to_string();
            let l = u32::from_le_bytes(raw[i + 1 + n..i + 5 + n].try_into().unwrap()) as usize;
            let mut buf = vec![0u8; l + 4];
            buf[..l].copy_from_slice(&raw[i + 5 + n..i + 5 + n + l]);
            secs.insert(k, (buf, l));
            i += 5 + n + l;
        }
        let get = |k: &str| -> Result<(&[u8], usize), String> {
            secs.get(k).map(|(b, l)| (b.as_slice(), *l)).ok_or_else(|| format!("missing section {k}"))
        };
        let cut = |k: &str| -> Result<&[u8], String> {
            let (b, l) = get(k)?;
            Ok(&b[..l])
        };

        let h: Value = serde_json::from_slice(cut("hdr")?).map_err(|e| e.to_string())?;
        let kana = kana_table();

        let mut cps = Vec::new();
        let mut x = 0u32;
        let mut sh = 0u32;
        let mut acc = 0u32;
        for &b in cut("cp")? {
            x |= ((b & 127) as u32) << sh;
            sh += 7;
            if b < 128 {
                acc += x;
                cps.push(char::from_u32(acc).ok_or("invalid codepoint")?);
                x = 0;
                sh = 0;
            }
        }

        let mut rs = vec![String::new()];
        for &b in cut("rs")? {
            if b != 0 {
                rs.last_mut().unwrap().push(kana[b as usize]);
            } else {
                rs.push(String::new());
            }
        }

        let nc = cut("nc")?;
        let ri = cut("ri")?;
        let rh = cut("rh")?;
        let mut chars = HashMap::with_capacity(cps.len());
        let mut j = 0usize;
        let mut p = 0usize;
        let mut v = 4u32;
        for (idx, c) in cps.into_iter().enumerate() {
            let f = nc[idx];
            let n = (f & 15) as usize;
            let mut r = Vec::with_capacity(n);
            for _ in 0..n {
                let r_idx = (ri[j] as usize) | ((rh[j] as usize) << 8);
                r.push(rs[r_idx].clone());
                j += 1;
            }
            let id = if (f & 16) != 0 {
                let cur = v;
                v += 1;
                cur
            } else {
                0
            };
            chars.insert(c, CharEntry { id, r, p });
            p += n.saturating_sub(1);
        }

        let load_w = |name: &str, ax: usize, bits: usize| -> Result<Vec<f32>, String> {
            let entry = h.get(name).and_then(|v| v.as_array()).ok_or_else(|| format!("missing hdr {name}"))?;
            let sp: Vec<usize> = entry[0].as_array().ok_or("bad shape")?.iter().map(|v| v.as_u64().unwrap() as usize).collect();
            let row: usize = sp[1..].iter().product();
            let total = sp[0] * row;
            let (sec_b, _) = get(name)?;
            let q = unpack_bits(sec_b, total, bits);
            let center = (1usize << (bits - 1)) as f32 - 0.5;
            let s_name = format!("{name}s");
            let sc: Vec<f32> = if entry.len() > 1 {
                let base = entry[1].as_f64().unwrap() as f32;
                let step = entry[2].as_f64().unwrap() as f32;
                let (sb, _) = get(&s_name)?;
                unpack_bits(sb, sp[0], 4).into_iter().map(|z| 2.0f32.powf(base + step * z as f32)).collect()
            } else {
                f16_slice(cut(&s_name)?)
            };
            let mut o = vec![0f32; q.len()];
            for idx in 0..q.len() {
                let s_idx = if ax != 0 { idx / row } else { idx % row };
                o[idx] = (q[idx] as f32 - center) * sc[s_idx];
            }
            Ok(o)
        };

        let load_vec = |name: &str| -> Result<Vec<f32>, String> {
            let entry = h.get(name).and_then(|v| v.as_array()).ok_or_else(|| format!("missing hdr {name}"))?;
            let raw_b = cut(name)?;
            if entry.len() > 1 {
                let scale = entry[1].as_f64().unwrap() as f32;
                Ok(raw_b.iter().map(|&b| (b as i8) as f32 * scale).collect())
            } else {
                Ok(f16_slice(raw_b))
            }
        };

        let de = h["emb"][0][1].as_u64().unwrap() as usize;
        let d = h["up"][0][1].as_u64().unwrap() as usize;
        let do_ = h["out"][0][1].as_u64().unwrap() as usize;
        let dx = h["w1.0"][0][1].as_u64().unwrap() as usize;
        let loops = h["loops"].as_u64().unwrap() as usize;
        let th = h.get("th").and_then(|v| v.as_f64()).unwrap_or(0.0) as f32;
        let ab = h.get("ab")
            .and_then(|v| v.as_array())
            .map(|a| a.iter().map(|x| x.as_f64().unwrap() as f32).collect())
            .unwrap_or_default();

        let emb = load_w("emb", 1, 2)?;
        let up = load_w("up", 0, 2)?;
        let pe = load_w("pe", 1, 2)?;
        let out = load_w("out", 0, 2)?;
        let acc = if h.get("acc").is_some() { Some(load_w("acc", 0, 2)?) } else { None };
        let w = (0..2)
            .map(|b| -> Result<Block, String> {
                Ok(Block {
                    dw: load_w(&format!("dw.{b}"), 1, 4)?,
                    w1: load_w(&format!("w1.{b}"), 0, 2)?,
                    w2: load_w(&format!("w2.{b}"), 0, 2)?,
                })
            })
            .collect::<Result<Vec<_>, _>>()?;
        let g = load_vec("g")?;
        let b = load_vec("b")?;
        let pe0 = h["pe"][0][0].as_u64().unwrap() as usize;
        let (bias_b, _) = get("bias")?;
        let bias = unpack_bits(bias_b, pe0, 6).into_iter().map(|z| z as f32 / 4.0 - 10.0).collect();

        let mem = if let Some(arr) = h.get("mem").and_then(|v| v.as_array()) {
            let seed = arr[0].as_u64().unwrap();
            let seg = arr[1].as_u64().unwrap();
            let cnt = arr[2].as_u64().unwrap();
            let total = arr[3].as_u64().unwrap() as usize;
            let fp = arr[4].as_u64().unwrap() as u32;
            let (mb, _) = get("mem")?;
            let data = unpack_bits(mb, total, (fp + 4) as usize);
            Some(MemCfg { seed, seg, cnt, fp, data })
        } else {
            None
        };

        Ok(Self { de, d, do_, dx, loops, th, ab, chars, emb, up, pe, out, acc, w, g, b, bias, mem })
    }

    fn context(&self, x: &[u32]) -> (Vec<f32>, Option<Vec<f32>>) {
        let (d, de, dx) = (self.d, self.de, self.dx);
        let n = x.len();
        let mut e = vec![0f32; n * de];
        for (i, &v) in x.iter().enumerate() {
            let v = v as usize;
            e[i * de..i * de + de].copy_from_slice(&self.emb[v * de..v * de + de]);
        }
        let mut h = rn(&matmul(&e, n, de, &self.up, d), d);
        let mut t = 0usize;
        for _ in 0..self.loops {
            for blk in &self.w {
                let mut r = rn(&h, d);
                let mut y = vec![0f32; n * d];
                for i in 0..n {
                    for j in 0..d {
                        r[i * d + j] = r[i * d + j] * self.g[t * d + j] + self.b[t * d + j];
                    }
                }
                for i in 0..n {
                    for k in 0..7usize {
                        let s = i as isize + k as isize - 3;
                        if s >= 0 && (s as usize) < n {
                            let su = s as usize;
                            for j in 0..d {
                                y[i * d + j] += r[su * d + j] * blk.dw[j * 7 + k];
                            }
                        }
                    }
                }
                let mut a = matmul(&y, n, d, &blk.w1, dx);
                for v in &mut a {
                    if *v < 0.0 {
                        *v = 0.0;
                    }
                }
                let z = matmul(&a, n, dx, &blk.w2, d);
                for i in 0..h.len() {
                    h[i] += z[i];
                }
                t += 1;
            }
        }
        h = rn(&h, d);
        let out = matmul(&h, n, d, &self.out, self.do_);
        let acc = self.acc.as_ref().map(|a| matmul(&h, n, d, a, 9));
        (out, acc)
    }

    fn recall(&self, x: &[u32], p: usize) -> i32 {
        let Some(mem) = &self.mem else { return -1 };
        for (t, &(a, b)) in TPL.iter().enumerate().rev() {
            let pi = p as isize;
            if pi - a < 0 || pi + b >= x.len() as isize {
                continue;
            }
            let mut h = (t + 1) as u64;
            for o in -a..=b {
                let xv = x[(pi + o) as usize] as u64;
                h = mix(h.wrapping_add(xv).wrapping_add(1).wrapping_mul(M64));
            }
            h = mix(h.wrapping_add(mem.seed.wrapping_mul(M64)));
            let st = ((((h >> 32) as u128) * ((mem.cnt * mem.seg) as u128)) >> 32) as usize;
            let g = mix(h ^ M64);
            let mut r = mem.data[st];
            let seg = mem.seg as usize;
            for k in 1..4usize {
                let idx = (st + k * seg) ^ (((g >> (16 * (k - 1))) as usize) & (seg - 1));
                r ^= mem.data[idx];
            }
            let fp_mask = (1u64 << mem.fp) - 1;
            if (r >> 4) as u64 == ((mix(g.wrapping_add(M64)) >> 20) & fp_mask) {
                return (r & 15) as i32;
            }
        }
        -1
    }

    /// Convert a Japanese sentence into marked kana reading (`'`, `/`, `_`).
    pub fn reading(&self, text: &str) -> String {
        let r = rx();
        let normalized = norm(text);
        let cleaned = r.pun.replace_all(&normalized, "、");
        let mut t: Vec<char> = Vec::new();
        let mut arabic: HashSet<usize> = HashSet::new();
        for c in cleaned.chars() {
            if c == '\u{e001}' {
                arabic.insert(t.len());
            } else {
                t.push(c);
            }
        }
        let mut out: Vec<OutEntry> = Vec::with_capacity(t.len());
        let mut amb: Vec<usize> = Vec::new();
        for (i, &c) in t.iter().enumerate() {
            let up = c.to_ascii_uppercase();
            if up.is_ascii_uppercase() {
                out.push(OutEntry { c, r: LET[(up as u8 - b'A') as usize].to_string(), head: None, fall: None });
            } else if let Some(e) = self.chars.get(&c) {
                out.push(OutEntry { c, r: e.r[0].clone(), head: None, fall: None });
                if e.r.len() > 1 {
                    amb.push(i);
                }
            } else {
                let k = if ('ぁ'..='ゖ').contains(&c) {
                    char::from_u32(c as u32 + 96).unwrap()
                } else {
                    c
                };
                let reading = if ('ァ'..='ヺ').contains(&k) || k == 'ー' {
                    k.to_string()
                } else {
                    String::new()
                };
                out.push(OutEntry { c, r: reading, head: None, fall: None });
            }
        }
        if t.is_empty() {
            return String::new();
        }

        let mut x = Vec::with_capacity(t.len() + 2);
        x.push(0u32);
        for &c in &t {
            let id = if c == '、' {
                1
            } else if let Some(e) = self.chars.get(&c) {
                if e.id != 0 { e.id } else if is_kanji(c) { 2 } else { 3 }
            } else if is_kanji(c) {
                2
            } else {
                3
            };
            x.push(id);
        }
        x.push(0u32);

        let (z, ac) = self.context(&x);
        let n = self.do_;
        for &i in &amb {
            let e = &self.chars[&t[i]];
            let mut scores = Vec::with_capacity(e.r.len());
            for k in 0..e.r.len() {
                if k == 0 {
                    scores.push(0.0f32);
                } else {
                    let mut s = self.bias[e.p + k - 1];
                    for j in 0..n {
                        s += self.pe[(e.p + k - 1) * n + j] * z[(i + 1) * n + j];
                    }
                    scores.push(s);
                }
            }
            let mut a = 0usize;
            let mut b: Option<usize> = None;
            for k in 1..scores.len() {
                if scores[k] > scores[a] {
                    b = Some(a);
                    a = k;
                } else if b.map_or(true, |bi| scores[k] > scores[bi]) {
                    b = Some(k);
                }
            }
            out[i].r = e.r[a].clone();
            if self.mem.is_some() && b.map_or(false, |bi| scores[a] - scores[bi] <= self.th) {
                let v = self.recall(&x, i + 1);
                if v >= 0 && (v as usize) < e.r.len() && (v as usize) != a {
                    out[i].r = e.r[v as usize].clone();
                }
            }
        }

        if let Some(ac) = ac {
            let top = |o: usize, a: usize, b: usize| -> usize {
                let mut m = a;
                for k in (a + 1)..b {
                    if ac[o + k] + self.ab[k] > ac[o + m] + self.ab[m] {
                        m = k;
                    }
                }
                m - a
            };
            for (i, e) in out.iter_mut().enumerate() {
                let o = (i + 1) * 9;
                e.head = Some(top(o, 0, 2));
                e.fall = Some(top(o, 2, 9));
            }
        }

        calendar(&mut out, &arabic);
        marks(&out)
    }
}

struct Phrase {
    kana: Vec<char>,
    src: Vec<usize>,
    fall: i32,
    pause: bool,
}

fn is_o_row(c: char) -> bool {
    matches!(c, 'オ' | 'コ' | 'ゴ' | 'ソ' | 'ゾ' | 'ト' | 'ド' | 'ノ' | 'ホ' | 'ボ' | 'ポ' | 'モ' | 'ヨ' | 'ロ' | 'ヲ' | 'ョ' | 'ォ')
}

fn is_e_row(c: char) -> bool {
    matches!(c, 'エ' | 'ケ' | 'ゲ' | 'セ' | 'ゼ' | 'テ' | 'デ' | 'ネ' | 'ヘ' | 'ベ' | 'ペ' | 'メ' | 'レ' | 'ェ')
}

fn is_kana_char(c: char) -> bool {
    ('\u{3041}'..='\u{30fa}').contains(&c) || c == 'ー'
}

fn is_small_kana(c: char) -> bool {
    matches!(c, 'ァ' | 'ィ' | 'ゥ' | 'ェ' | 'ォ' | 'ャ' | 'ュ' | 'ョ' | 'ヮ')
}

fn marks(out: &[OutEntry]) -> String {
    let mut phrases: Vec<Phrase> = Vec::new();
    let mut sep = false;
    for (idx, e) in out.iter().enumerate() {
        if e.c == '、' {
            sep = !phrases.is_empty();
            continue;
        }
        if e.r.is_empty() {
            continue;
        }
        let head = e.head.unwrap_or(0) != 0;
        if phrases.is_empty() || sep || head {
            phrases.push(Phrase { kana: Vec::new(), src: Vec::new(), fall: -1, pause: sep });
        }
        sep = false;
        let p = phrases.last_mut().unwrap();
        let r_chars: Vec<char> = e.r.chars().collect();
        if let Some(fall) = e.fall {
            if fall != 0 && p.fall < 0 {
                let mut k = fall.min(r_chars.len());
                if r_chars.get(k).copied().map_or(false, is_small_kana) {
                    k += 1;
                }
                p.fall = (p.kana.len() + k) as i32;
            }
        }
        for ch in r_chars {
            p.src.push(idx);
            p.kana.push(ch);
        }
    }

    let mut res = String::new();
    for (n, p) in phrases.iter().enumerate() {
        if n > 0 {
            res.push(if p.pause { '_' } else { '/' });
        }
        for i in 0..p.kana.len() {
            let c = p.kana[i];
            let before = if i > 0 { p.kana[i - 1] } else { '\0' };
            let next = p.kana.get(i + 1).copied().unwrap_or('-');
            let o = c == 'ウ' && is_o_row(before);
            let e_long = c == 'イ' && is_e_row(before);
            let joins = if i > 0 {
                let a = p.src[i - 1];
                let b = p.src[i];
                a == b
                    || (o
                        && ((is_kana_char(out[a].c) && is_kana_char(out[b].c) && out[a].c != 'の')
                            || out[b].c == '日'
                            || out[b].c == '除'))
            } else {
                false
            };
            let long = (o || e_long) && !is_small_kana(next) && joins;
            if p.fall == i as i32 && i > 0 {
                res.push('\'');
            }
            res.push(if long { 'ー' } else { c });
        }
        if p.fall == p.kana.len() as i32 {
            res.push('\'');
        }
    }
    res
}
