//! Text -> words with readings -> what the accent model sees. A port of App/Mini.swift for systems without Swift;
//! `system` is the operating system's own reader: text -> (word, katakana), gaps with an empty reading.
use crate::tables::*;
use std::collections::HashMap;

pub type Word = (String, String);
pub type Fix = HashMap<String, String>;

pub fn fix_table(tsv: &str) -> Fix {
    tsv.lines().filter_map(|l| l.split_once('\t')).map(|(a, b)| (a.to_string(), b.to_string())).collect()
}

/// A word whose reading the system must give; the others are read as they are written.
pub fn needs(w: &str) -> bool {
    w.chars().any(|c| matches!(c, '\u{4e00}'..='\u{9fff}' | '々' | '〆' | 'ヶ' | '0'..='9' | 'A'..='Z' | 'a'..='z'))
}
pub fn kata(w: &str) -> String {
    w.chars().map(|c| if ('\u{3041}'..='\u{3096}').contains(&c) { char::from_u32(c as u32 + 0x60).unwrap() } else { c }).collect()
}
/// A word as the system gave it, with the particles は and へ as they sound.
pub fn word(w: &str, yomi: &str) -> Word {
    let k = match w { "は" => "ワ".into(), "へ" => "エ".into(), _ if needs(w) => kata(yomi), _ => kata(w) };
    (w.to_string(), k)
}

pub fn words(prepared: &str, fix: &Fix, system: &mut dyn FnMut(&str) -> Vec<Word>) -> (String, Vec<Word>) {
    let t = digits(&capitals(prepared));
    let c: Vec<char> = t.chars().collect();
    let text = |a: usize, b: usize| c[a..b].iter().collect::<String>();
    let mut ws: Vec<Word> = vec![];
    let (mut at, mut i) = (0, 0);
    while i < c.len() {
        if !c[i].is_ascii_digit() { i += 1; continue }
        let run = |mut j: usize| { while j < c.len() && c[j].is_ascii_digit() { j += 1 } j };
        let mut e = run(i);
        // 1,200 and 1,234,567, but not 1,23
        if e - i <= 3 {
            let mut j = e;
            while j < c.len() && c[j] == ',' && run(j + 1) - (j + 1) >= 3 { j += 4 }
            while j > e && j < c.len() && c[j].is_ascii_digit() { j -= 4 }
            e = j;
        }
        let whole = text(i, e);
        let mut frac = String::new();
        if e + 1 < c.len() && c[e] == '.' && c[e + 1].is_ascii_digit() { let f = run(e + 1); frac = text(e, f); e = f }
        if i > at { ws.extend(system(&text(at, i))) }
        let (p, n) = read(&whole, &frac, &c[e..], i > 0 && c[i - 1] == '月');
        ws.extend(p);
        at = e + n;
        i = at.max(e);
    }
    if at < c.len() { ws.extend(system(&text(at, c.len()))) }
    let mut out: Vec<Word> = vec![];
    for i in 0..ws.len() {
        let (w, k) = &ws[i];
        let p = if i > 0 { ws[i - 1].0.as_str() } else { "" };
        let n = ws.get(i + 1).map_or("", |x| x.0.as_str());
        let k = [format!("{p}|{w}|"), format!("|{w}|{n}"), format!("|{w}|")].iter().find_map(|q| fix.get(q)).unwrap_or(k).clone();
        match out.last_mut() {
            Some(l) if l.0 == "新" && NEW.contains(&w.as_str()) => *l = (format!("新{w}"), format!("{}{k}", l.1)),
            _ => out.push((w.clone(), k)),
        }
    }
    (t, out)
}

/// There are no English words: letters are read one by one.
fn capitals(t: &str) -> String {
    let mut out = String::new();
    for c in t.chars() { if c.is_ascii_alphabetic() { out.push_str(LETTERS[c.to_ascii_uppercase() as usize - 65]) } else { out.push(c) } }
    out
}

// Kanji numerals before a counter -> digits (chain/kanji_ja.py)

const NUM: &str = "〇一二三四五六七八九十百千万億兆";
const ONE: &str = "〇一二三四五六七八九";
fn one(c: char) -> Option<i64> { ONE.chars().position(|x| x == c).map(|i| i as i64) }

fn value(s: &[char]) -> Option<i64> {
    if s.iter().all(|c| one(*c).is_some()) {
        if !(s.len() == 1 || s.len() >= 3) || s[0] == '〇' || s.len() > 17 { return None }
        return Some(s.iter().fold(0, |a, c| a * 10 + one(*c).unwrap()));
    }
    let (mut total, mut part, mut digit, mut big, mut unit) = (0i64, 0i64, None, 10i64.pow(16), 10_000i64);
    for &c in s {
        if let Some(d) = one(c) {
            if digit.is_some() || d == 0 { return None }
            digit = Some(d);
        } else if let Some(u) = match c { '十' => Some(10), '百' => Some(100), '千' => Some(1000), _ => None } {
            if u >= unit { return None }
            part += digit.unwrap_or(1) * u;
            digit = None;
            unit = u;
        } else {
            let u = match c { '万' => 10i64.pow(4), '億' => 10i64.pow(8), _ => 10i64.pow(12) };
            part += digit.unwrap_or(0);
            if part == 0 || u >= big { return None }
            total += part * u;
            part = 0;
            digit = None;
            big = u;
            unit = 10_000;
        }
    }
    Some(total + part + digit.unwrap_or(0))
}

fn unit(rest: &[char]) -> Option<&'static str> {
    let all = K.iter().map(|x| x.0).chain(SS.iter().map(|x| x.0)).chain(H.iter().map(|x| x.0)).chain(P.iter().map(|x| x.0)).chain(["つ"]);
    let head: String = rest.iter().take(8).collect();
    all.filter(|u| head.starts_with(u)).max_by_key(|u| u.chars().count())
}

fn digits(text: &str) -> String {
    let t: Vec<char> = text.chars().collect();
    let number = |c: char| NUM.contains(c) || c.is_ascii_digit();
    let (mut out, mut i) = (String::new(), 0);
    while i < t.len() {
        if !NUM.contains(t[i]) { out.push(t[i]); i += 1; continue }
        let mut j = i;
        while j < t.len() && NUM.contains(t[j]) { j += 1 }
        let run = &t[i..j];
        let s: String = run.iter().collect();
        let next = |k: usize| t.get(j + k).copied();
        let ends = |e: &str| t[..i].ends_with(&e.chars().collect::<Vec<_>>());
        let n = value(run);
        let mut ok = n.is_some() && !(i > 0 && BEFORE.contains(t[i - 1]));
        let lower = i > 2 && ends("分の") && number(t[i - 3]);
        let upper = next(0) == Some('分') && next(1) == Some('の') && next(2).is_some_and(number);
        if ok && !lower && !upper {
            let u = unit(&t[j..]).unwrap_or("");
            let bad = NOT.iter().find(|x| x.0 == u).map_or("", |x| x.1);
            ok = !u.is_empty() && !next(u.chars().count()).is_some_and(|c| bad.contains(c));
            if u == "つ" { ok = ok && run.len() == 1 && (1..10).contains(&n.unwrap()) }
            let su = format!("{s}{u}");
            if ["八代", "千歳", "千曲"].contains(&su.as_str()) || (su == "二本" && next(1) == Some('柳')) || (run.last() == Some(&'千') && u == "代") { ok = false }
            if su == "一体" && ends("三位") { ok = false }
            if su == "八分" && ends("村") { ok = false }
            if su == "十分" && !matches!(next(1), Some('前' | '後' | '間')) { ok = false }
        }
        if ok { out.push_str(&n.unwrap().to_string()) } else { out.push_str(&s) }
        i = j;
    }
    out
}

// A number in digits and the counter after it (chain/numbers_ja.py)

const D: [&str; 10] = ["ゼロ", "イチ", "ニ", "サン", "ヨン", "ゴ", "ロク", "ナナ", "ハチ", "キュウ"];
const SOME: &[&str] = &["イチ", "ハチ", "ジュウ"];
const MOST: &[&str] = &["イチ", "ハチ", "ジュウ", "ロク", "ヒャク", "ビャク", "ピャク"];
fn j(i: i64) -> String { ONE.chars().nth(i as usize).unwrap().to_string() }

fn cut(k: &str, which: &[&str]) -> String {
    for a in which {
        if let Some(h) = k.strip_suffix(a) {
            let b = match *a { "イチ" => "イッ", "ロク" => "ロッ", "ハチ" => "ハッ", "ジュウ" => "ジュッ", "ヒャク" => "ヒャッ", "ビャク" => "ビャッ", _ => "ピャッ" };
            return format!("{h}{b}");
        }
    }
    k.to_string()
}

fn small(mut n: i64) -> Vec<Word> {
    let mut out = vec![];
    for (u, k, r) in [(1000, "千", "セン"), (100, "百", "ヒャク"), (10, "十", "ジュウ")] {
        let q = n / u;
        n %= u;
        if q == 0 { continue }
        let y = match (u, q) {
            (1000, 3) => "サンゼン".into(), (1000, 8) => "ハッセン".into(),
            (100, 3) => "サンビャク".into(), (100, 6) => "ロッピャク".into(), (100, 8) => "ハッピャク".into(),
            _ => format!("{}{r}", if q > 1 { D[q as usize] } else { "" }),
        };
        out.push((format!("{}{k}", if q > 1 { j(q) } else { String::new() }), y));
    }
    if n > 0 { out.push((j(n), D[n as usize].into())) }
    out
}

fn whole(mut n: i64) -> Vec<Word> {
    if n == 0 { return vec![("〇".into(), "ゼロ".into())] }
    let mut out = vec![];
    for (u, k, r) in [(10i64.pow(12), "兆", "チョウ"), (10i64.pow(8), "億", "オク"), (10i64.pow(4), "万", "マン"), (1, "", "")] {
        let q = n / u;
        n %= u;
        if q == 0 { continue }
        let mut p = small(q);
        if k == "兆" { let l = p.last_mut().unwrap(); l.1 = cut(&l.1, SOME) }
        if !k.is_empty() && q == 1000 { out.push(("一千".into(), "イッセン".into())) } else { out.extend(p) }
        if !k.is_empty() { out.push((k.into(), r.into())) }
    }
    out
}

/// -> the words, and how many characters of `rest` the counter took
fn read(text: &str, frac: &str, rest: &[char], month: bool) -> (Vec<Word>, usize) {
    let ds: Vec<i64> = text.chars().filter_map(|c| c.to_digit(10)).map(i64::from).collect();
    let each = |v: &[i64]| v.iter().map(|d| (j(*d), D[*d as usize].to_string())).collect::<Vec<Word>>();
    if (ds.len() > 1 && ds[0] == 0) || ds.len() > 16 { return (each(&ds), 0) }
    let n = ds.iter().fold(0, |a, d| a * 10 + d);
    let mut p = whole(n);
    let mut un = unit(rest);
    let mut last = n % 10;
    if !frac.is_empty() {
        let f: Vec<i64> = frac.chars().filter_map(|c| c.to_digit(10)).map(i64::from).collect();
        last = *f.last().unwrap();
        let l = p.last_mut().unwrap();
        l.1 = cut(&l.1, SOME);
        p.push(("点".into(), "テン".into()));
        p.extend(each(&f));
        if un.is_some_and(|u| ["つ", "日", "月", "時", "人"].contains(&u)) { un = None }
    }
    let Some(u) = un else { return (p, 0) };
    let one = |w: &str, k: &str| vec![(w.to_string(), k.to_string())];
    if u == "分" && frac.is_empty() && rest.get(1) == Some(&'の') && rest.get(2).is_some_and(|c| c.is_ascii_digit()) {
        p.push(("分".into(), "ブン".into()));
        return (p, 1);
    }
    let k = p.last().unwrap().1.clone();
    let len = u.chars().count();
    if u == "つ" { return if n > 0 && n < 10 { (one(&format!("{}つ", j(n)), TSU[n as usize]), 1) } else { (p, 0) } }
    if (u == "日" || u == "日間") && frac.is_empty() {
        if let Some((_, day)) = DAY.iter().find(|d| d.0 == n) {
            let more = if len > 1 { "カン" } else { "" };
            if n == 1 && !month { return (vec![("一".into(), "イチ".into()), (u.into(), format!("ニチ{more}"))], len) }
            let mut head: Vec<char> = day.chars().collect();
            let tail = head.pop().unwrap();
            return (vec![(p.iter().map(|x| x.0.as_str()).collect(), head.into_iter().collect()), ("日".into(), format!("{tail}{more}"))], len);
        }
    }
    if u == "人" && (n == 1 || n == 2) { return (one(&format!("{}人", j(n)), if n == 1 { "ヒトリ" } else { "フタリ" }), 1) }
    if (u == "歳" || u == "才") && n == 20 { return (one("二十歳", "ハタチ"), 1) }
    let find = |t: &'static [(&'static str, &'static str)]| t.iter().find(|x| x.0 == u).map(|x| x.1);
    let (mut now, r);
    if let Some(x) = find(K) {
        now = cut(&k, MOST);
        r = if last == 3 && ["階", "軒", "階建て"].contains(&u) { let t: String = x.chars().skip(1).collect(); format!("{}{t}", if x.starts_with('カ') { "ガ" } else { "ゲ" }) } else { x.to_string() };
    } else if let Some(x) = find(SS) {
        now = cut(&k, SOME);
        r = if u == "足" && last == 3 { "ゾク".into() } else { x.to_string() };
    } else if let Some((_, x)) = H.iter().find(|x| x.0 == u) {
        now = cut(&k, MOST);
        r = (if now != k { x[1] } else if ["サン", "ゼン", "セン", "マン"].iter().any(|e| k.ends_with(e)) { x[2] }
             else if last == 4 && "分泊発".contains(u.chars().next().unwrap()) { x[1] } else { x[0] }).to_string();
    } else {
        let x = P.iter().find(|x| x.0 == u).unwrap();
        now = k.clone();
        r = x.1.to_string();
        if frac.is_empty() { if let Some(y) = x.2.iter().find(|y| y.0 == last) { now = y.1.into() } }
    }
    p.last_mut().unwrap().1 = std::mem::take(&mut now);
    p.push((u.into(), r));
    (p, len)
}

// What the accent model sees (accent/feat.py)

fn hash(s: &str) -> u16 {
    let mut c = !0u32;
    for b in s.bytes() { c ^= b as u32; for _ in 0..8 { c = if c & 1 == 1 { 0xEDB8_8320 ^ (c >> 1) } else { c >> 1 } } }
    (!c % 3072) as u16
}
fn mora(s: &str) -> Option<u16> { MORAS.iter().position(|m| *m == s).map(|i| i as u16) }

fn split(kana: &str) -> Vec<String> {
    let c: Vec<char> = kana.chars().filter(|c| matches!(c, '\u{30a1}'..='\u{30fa}' | 'ー')).collect();
    let (mut out, mut i) = (vec![], 0);
    while i < c.len() {
        let two: String = c[i..(i + 2).min(c.len())].iter().collect();
        if i + 1 < c.len() && "ァィゥェォャュョヮ".contains(c[i + 1]) && mora(&two).is_some() { out.push(two); i += 2 } else { out.push(c[i].to_string()); i += 1 }
    }
    out.retain(|m| mora(m).is_some());
    out
}

pub fn features(ws: &[Word]) -> (Vec<String>, Vec<u16>) {
    let (mut names, mut f): (Vec<String>, Vec<u16>) = (vec![], vec![]);
    for (w, k) in ws {
        let mut m = split(k);
        if m.is_empty() {
            if !names.is_empty() && !w.trim().is_empty() {
                let at = f.len() - 4;
                f[at] = match w.chars().next().unwrap() { '、' | ',' => 1, '。' | '.' | '!' | '?' | '！' | '？' => 2, _ => f[at].max(3) };
            }
            continue;
        }
        if names.is_empty() && m[0] == "ー" { m.remove(0); }
        let (a, b, c) = (hash(w), hash(&format!("^{}", w.chars().next().unwrap())), hash(&format!("${}", w.chars().last().unwrap())));
        for (i, x) in m.into_iter().enumerate() { f.extend([mora(&x).unwrap(), if i == 0 { 2 } else { 1 }, 0, a, b, c]); names.push(x) }
    }
    (names, f)
}
