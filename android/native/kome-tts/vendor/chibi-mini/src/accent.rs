//! The accent model of accent/net4.py (one block used several times), and the choice of its answers (accent/decode.py, chain/ending.py).
use std::collections::HashMap;

const E: usize = 32;
const HEAD: usize = 32;

pub struct Accent { d: usize, loops: usize, words: usize, t: HashMap<String, Vec<f32>> }

fn half(h: u16) -> f32 {
    let (s, e, m) = ((h >> 15) as u32, ((h >> 10) & 31) as i32, (h & 1023) as f32);
    let v = if e == 0 { m * 2f32.powi(-24) } else if e == 31 { f32::INFINITY } else { (1.0 + m / 1024.0) * 2f32.powi(e - 15) };
    if s == 1 { -v } else { v }
}

/// The exact GELU needs erf; this one is good to about 1e-7.
fn gelu(x: f32) -> f32 {
    let z = (x as f64) / std::f64::consts::SQRT_2;
    let a = z.abs();
    let t = 1.0 / (1.0 + 0.5 * a);
    let p = [-1.26551223, 1.00002368, 0.37409196, 0.09678418, -0.18628806, 0.27886807, -1.13520398, 1.48851587, -0.82215223, 0.17087277];
    let mut q = 0.0;
    for c in p.iter().rev() { q = q * t + c }
    let r = t * (-a * a + q).exp();
    let erf = if z >= 0.0 { 1.0 - r } else { r - 1.0 };
    ((x as f64) * 0.5 * (1.0 + erf)) as f32
}

impl Accent {
    pub fn open(b: &[u8]) -> Result<Self, String> {
        if b.len() < 8 || &b[..4] != b"CMA2" { return Err("not an accent file".into()) }
        let n = u32::from_le_bytes([b[4], b[5], b[6], b[7]]) as usize;
        let head: serde_json::Value = serde_json::from_slice(b.get(8..8 + n).ok_or("short file")?).map_err(|e| e.to_string())?;
        let (mut at, mut t) = (8 + n, HashMap::new());
        for h in head["t"].as_array().ok_or("bad header")? {
            let name = h[0].as_str().ok_or("bad name")?.to_string();
            let shape: Vec<usize> = h[2].as_array().ok_or("bad shape")?.iter().map(|v| v.as_u64().unwrap_or(0) as usize).collect();
            let size: usize = shape.iter().product();
            let two = |i: usize| -> Result<f32, String> { Ok(half(u16::from_le_bytes([*b.get(i).ok_or("short file")?, *b.get(i + 1).ok_or("short file")?]))) };
            let mut v = Vec::with_capacity(size);
            if h[1].as_u64() == Some(4) {
                let scales = at + size / 2;
                for i in 0..size {
                    let c = *b.get(at + i / 2).ok_or("short file")?;
                    let c = if i % 2 == 0 { c & 15 } else { c >> 4 };
                    v.push((c as f32 - 8.0) * two(scales + i / 32 * 2)?);
                }
                at = scales + size / 16;
            } else {
                for i in 0..size { v.push(two(at + 2 * i)?) }
                at += 2 * size;
            }
            t.insert(name, v);
        }
        let size = |i: usize| head["sizes"][i].as_u64().map(|v| v as usize).ok_or("bad sizes");
        let (d, loops, words, ff) = (size(0)?, size(1)?, size(2)?, size(3)?);
        let need = [("mora.weight", 192 * E), ("word.weight", words * E), ("start.weight", 4 * E), ("mark.weight", 4 * E), ("inp.weight", 3 * E * d), ("inp.bias", d),
            ("qkv.weight", 3 * d * d), ("o.weight", d * d), ("conv.weight", 7 * d), ("conv.bias", d), ("a.weight", d * ff), ("a.bias", ff), ("b.weight", d * ff), ("b.bias", d),
            ("g", (3 * loops + 1) * d), ("c", (3 * loops + 1) * d), ("out.weight", 7 * d), ("out.bias", 7)];
        if d == 0 || d % HEAD != 0 || words == 0 { return Err("bad sizes".into()) }
        for (k, n) in need { if t.get(k).map(Vec::len) != Some(n) { return Err(format!("{k} is not right")) } }
        Ok(Self { d, loops, words, t })
    }

    fn w(&self, n: &str) -> &[f32] { &self.t[n] }

    fn linear(&self, name: &str, x: &[f32], inputs: usize, bias: bool) -> Vec<f32> {
        let w = self.w(&format!("{name}.weight"));
        let outs = w.len() / inputs;
        let mut y = vec![0f32; x.len() / inputs * outs];
        for (row, to) in x.chunks_exact(inputs).zip(y.chunks_exact_mut(outs)) {
            for (o, r) in to.iter_mut().zip(w.chunks_exact(inputs)) { *o = r.iter().zip(row).map(|(a, b)| a * b).sum() }
        }
        if bias {
            let b = self.w(&format!("{name}.bias"));
            for row in y.chunks_exact_mut(outs) { for (v, b) in row.iter_mut().zip(b) { *v += b } }
        }
        y
    }

    /// Layer norm with the scales of its place among the uses of the block.
    fn norm(&self, at: usize, x: &[f32]) -> Vec<f32> {
        let d = self.d;
        let (w, b) = (&self.w("g")[at * d..(at + 1) * d], &self.w("c")[at * d..(at + 1) * d]);
        let mut y = x.to_vec();
        for row in y.chunks_exact_mut(d) {
            let m = row.iter().sum::<f32>() / d as f32;
            let s = (row.iter().map(|v| (v - m) * (v - m)).sum::<f32>() / d as f32 + 1e-5).sqrt();
            for i in 0..d { row[i] = (row[i] - m) / s * w[i] + b[i] }
        }
        y
    }

    /// Six numbers a mora (accent/feat.py) -> seven logits a mora.
    pub fn run(&self, f: &[u16]) -> Vec<f32> {
        let (n, d, heads) = (f.len() / 6, self.d, self.d / HEAD);
        let at = |t: &str, i: usize| { let w = self.w(t); &w[i * E..(i + 1) * E] };
        let word = |i: u16| at("word.weight", i as usize % self.words);
        let mut x = Vec::with_capacity(n * 3 * E);
        for r in f.chunks_exact(6) {
            x.extend_from_slice(at("mora.weight", r[0] as usize));
            let (a, b, c) = (word(r[3]), word(r[4]), word(r[5]));
            x.extend((0..E).map(|i| a[i] + b[i] + c[i]));
            let (a, b) = (at("start.weight", r[1] as usize), at("mark.weight", r[2] as usize));
            x.extend((0..E).map(|i| a[i] + b[i]));
        }
        let mut x = self.linear("inp", &x, 3 * E, true);
        for (p, row) in x.chunks_exact_mut(d).enumerate() {
            for k in 0..d / 2 {
                let a = p as f32 * (-(10000f32.ln()) * (2 * k) as f32 / d as f32).exp();
                row[k] += a.sin() * 0.3;
                row[d / 2 + k] += a.cos() * 0.3;
            }
        }
        for l in 0..self.loops {
            let q = self.linear("qkv", &self.norm(3 * l, &x), d, false);
            let mut y = vec![0f32; n * d];
            for k in (0..heads).map(|k| k * HEAD) {
                for i in 0..n {
                    let a = &q[i * 3 * d + k..][..HEAD];
                    let mut s: Vec<f32> = (0..n).map(|j| a.iter().zip(&q[j * 3 * d + d + k..][..HEAD]).map(|(a, b)| a * b).sum::<f32>() / (HEAD as f32).sqrt()).collect();
                    let top = s.iter().cloned().fold(f32::MIN, f32::max);
                    s.iter_mut().for_each(|v| *v = (*v - top).exp());
                    let all: f32 = s.iter().sum();
                    let to = &mut y[i * d + k..][..HEAD];
                    for (j, p) in s.iter().enumerate() {
                        for (o, v) in to.iter_mut().zip(&q[j * 3 * d + 2 * d + k..][..HEAD]) { *o += p / all * v }
                    }
                }
            }
            let y = self.linear("o", &y, d, false);
            x.iter_mut().zip(y).for_each(|(a, b)| *a += b);
            let y = self.norm(3 * l + 1, &x);
            let (w, b) = (self.w("conv.weight"), self.w("conv.bias"));
            for i in 0..n { for c in 0..d {
                let mut v = b[c];
                for t in 0..7 { let j = i + t; if j >= 3 && j - 3 < n { v += w[c * 7 + t] * y[(j - 3) * d + c] } }
                x[i * d + c] += v;
            } }
            let mut y = self.linear("a", &self.norm(3 * l + 2, &x), d, true);
            y.iter_mut().for_each(|v| *v = gelu(*v));
            let y = self.linear("b", &y, self.w("a.bias").len(), true);
            x.iter_mut().zip(y).for_each(|(a, b)| *a += b);
        }
        self.linear("out", &self.norm(3 * self.loops, &x), d, true)
    }
}

fn logs(x: &[f32]) -> Vec<f64> {
    let top = x.iter().cloned().fold(f32::MIN, f32::max) as f64;
    let all: f64 = x.iter().map(|v| (*v as f64 - top).exp()).sum();
    x.iter().map(|v| *v as f64 - top - all.ln()).collect()
}

/// The likeliest falls and boundaries with at most one fall in a phrase.
pub fn decode(p: &[f32]) -> Vec<(usize, usize)> {
    let n = p.len() / 7;
    let mut now: [Option<f64>; 2] = [Some(0.0), None];
    let mut back: Vec<[(usize, usize, usize); 2]> = vec![];
    for (i, r) in p.chunks_exact(7).enumerate() {
        let (f, b) = (logs(&r[..2]), logs(&r[2..5]));
        let (mut next, mut from): ([Option<f64>; 2], _) = ([None, None], [(0, 0, 0); 2]);
        for s in 0..2 {
            let Some(v) = now[s] else { continue };
            for a in 0..2 {
                if a == 1 && s == 1 { continue }
                for c in 0..if i == n - 1 { 1 } else { 3 } {
                    let t = if c > 0 { 0 } else { s | a };
                    let x = v + f[a] + if i == n - 1 { 0.0 } else { b[c] };
                    if next[t].is_none_or(|o| x > o) { next[t] = Some(x); from[t] = (s, a, c) }
                }
            }
        }
        back.push(from);
        now = next;
    }
    let mut s = if now[1].unwrap_or(f64::MIN) > now[0].unwrap_or(f64::MIN) { 1 } else { 0 };
    let mut out: Vec<(usize, usize)> = back.iter().rev().map(|b| { let (q, a, c) = b[s]; s = q; (a, c) }).collect();
    out.reverse();
    out
}

const TAILS: [&str; 12] = ["", "カ", "ガ", "ネ", "ヨ", "ヨネ", "カネ", "カラ", "ノデ", "ケド", "ケレド", "ト"];

/// Polite endings carry their own fall: put it where a phrase has none.
pub fn polite(reading: &str) -> String {
    let mut out = String::new();
    for part in reading.split_inclusive(['/', '_']) {
        let (body, mark) = match part.char_indices().last() { Some((i, '/' | '_')) => part.split_at(i), _ => (part, "") };
        let mut done = false;
        if !body.contains('\'') {
            'rules: for (before, after, lead) in [("マショ", &["ウ"][..], 2), ("マセ", &["ン", "ンデシタ"][..], 2), ("マ", &["ス", "シタ", "シテ"][..], 2)] {
                // the leftmost place, as a search would find it
                let mut best: Option<usize> = None;
                for a in after { for t in TAILS.iter().chain(["シ"].iter()) {
                    let end = format!("{before}{a}{t}");
                    if let Some(head) = body.strip_suffix(end.as_str()) {
                        let at = head.len() + before.len();
                        if head.chars().count() >= lead && best.is_none_or(|b| at < b) { best = Some(at) }
                    }
                } }
                if let Some(at) = best {
                    out.push_str(&body[..at]); out.push('\''); out.push_str(&body[at..]);
                    done = true;
                    break 'rules;
                }
            }
        }
        if !done { out.push_str(body) }
        out.push_str(mark);
    }
    out
}
