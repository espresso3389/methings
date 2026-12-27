//! The voice of mame-tts (chibi-tts-looped-cnn, shunmoridev, Apache-2.0): a port of its src/chibi-tts-looped-cnn.js for whole
//! sentences. The sounds are made as in chibi-tts (Apache-2.0) and tiny-voca (Apache-2.0).
use std::collections::HashMap;
use std::f64::consts::PI;

const SR: f64 = 24000.0;
const HOP: usize = 256;
const OUT: usize = 135;
pub const VOICES: [&str; 4] = ["yamato", "mio", "heart", "michael"];
const MID: [f32; 4] = [-0.24, 0.778, -0.12, -0.653];
/// The symbols of layout ja-l1-1.
pub const SYMBOLS: &str = "<pad> <bos> <eos> <sp> <unk> _ ? ! a i u e o A I U E O k g s z t d n h b p m y r w f j v N cl sh ch ts ky gy hy by py my ny ry fy ty dy kw gw";

pub struct Voice { d: usize, ex: usize, enc: (usize, usize), dec: (usize, usize), w: HashMap<String, Vec<f32>> }

pub struct Say { pub voice: usize, pub speed: f32, /// semitones
    pub shift: f32, pub range: f32, pub seed: u64 }

fn half(h: u16) -> f32 {
    let (e, f) = ((h >> 10 & 31) as i32, (h & 1023) as f32);
    let v = if e != 0 { 2f32.powi(e - 15) * (1.0 + f / 1024.0) } else { 2f32.powi(-14) * f / 1024.0 };
    if h >> 15 == 1 { -v } else { v }
}

/// Every row over its root mean square.
fn rms(x: &[f32], d: usize) -> Vec<f32> {
    let mut o = x.to_vec();
    for r in o.chunks_exact_mut(d) {
        let s = 1.0 / (r.iter().map(|v| v * v).sum::<f32>() / d as f32 + 1.2e-7).sqrt();
        r.iter_mut().for_each(|v| *v *= s);
    }
    o
}

/// (n, k) x (k, m), four rows of the matrix at a time
fn product(a: &[f32], k: usize, b: &[f32], m: usize) -> Vec<f32> {
    let mut o = vec![0f32; a.len() / k * m];
    for (x, y) in a.chunks_exact(k).zip(o.chunks_exact_mut(m)) {
        let mut j = 0;
        while j + 4 <= k {
            let (p, q, r, s) = (x[j], x[j + 1], x[j + 2], x[j + 3]);
            if p != 0.0 || q != 0.0 || r != 0.0 || s != 0.0 {
                let (b0, rest) = b[j * m..(j + 4) * m].split_at(m);
                let (b1, rest) = rest.split_at(m);
                let (b2, b3) = rest.split_at(m);
                for (((( y, b0), b1), b2), b3) in y.iter_mut().zip(b0).zip(b1).zip(b2).zip(b3) { *y += p * b0 + q * b1 + r * b2 + s * b3 }
            }
            j += 4;
        }
        while j < k { for (y, b) in y.iter_mut().zip(&b[j * m..(j + 1) * m]) { *y += x[j] * b } j += 1 }
    }
    o
}

/// Small random numbers, the same for the same seed.
struct Noise(u64);
impl Noise {
    fn next(&mut self) -> f64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        ((z ^ (z >> 31)) >> 11) as f64 / (1u64 << 53) as f64
    }
    fn gauss(&mut self, n: usize) -> Vec<f64> {
        let mut o = Vec::with_capacity(n + 1);
        while o.len() < n {
            let (r, a) = ((-2.0 * (1.0 - self.next()).ln()).sqrt(), 2.0 * PI * self.next());
            o.push(r * a.cos());
            o.push(r * a.sin());
        }
        o.truncate(n);
        o
    }
}

struct Fft { c: Vec<f64>, s: Vec<f64>, rev: Vec<usize> }
impl Fft {
    fn new(n: usize) -> Self {
        let bits = n.trailing_zeros();
        let at = |i: usize| 2.0 * PI * i as f64 / n as f64;
        Self { c: (0..n / 2).map(|i| at(i).cos()).collect(), s: (0..n / 2).map(|i| -at(i).sin()).collect(),
               rev: (0..n).map(|i| i.reverse_bits() >> (usize::BITS - bits)).collect() }
    }
    fn run(&self, re: &mut [f64], im: &mut [f64]) {
        let n = self.rev.len();
        for i in 0..n { let j = self.rev[i]; if j > i { re.swap(i, j); im.swap(i, j) } }
        let (mut h, mut st) = (1, n / 2);
        while h < n {
            for i in (0..n).step_by(2 * h) {
                for j in 0..h {
                    let (a, b, w) = (i + j, i + j + h, j * st);
                    let (x, y) = (re[b] * self.c[w] - im[b] * self.s[w], re[b] * self.s[w] + im[b] * self.c[w]);
                    re[b] = re[a] - x; im[b] = im[a] - y;
                    re[a] += x; im[a] += y;
                }
            }
            h *= 2;
            st /= 2;
        }
    }
}

/// Filters a source piece by piece: `cep` gives the cepstrum of piece j, `turn` a phase to add.
fn shape(src: &[f64], n: usize, hop: usize, cep: impl Fn(usize, &mut [f64]), mut turn: impl FnMut(usize, usize) -> f64) -> Vec<f64> {
    let (fft, h, len) = (Fft::new(n), n / 2, src.len());
    let w: Vec<f64> = (0..n).map(|i| 0.5 - 0.5 * (2.0 * PI * i as f64 / n as f64).cos()).collect();
    let (mut acc, mut sum) = (vec![0f64; len + 2 * n], vec![0f64; len + 2 * n]);
    let (mut a, mut b, mut x, mut y) = (vec![0f64; n], vec![0f64; n], vec![0f64; n], vec![0f64; n]);
    for j in 0..len / hop + 3 {
        let at = j * hop; // h samples later than in the source
        a.fill(0.0);
        b.fill(0.0);
        cep(j, &mut a);
        fft.run(&mut a, &mut b);
        for i in 0..n { let s = at + i; x[i] = if s >= h && s - h < len { src[s - h] * w[i] } else { 0.0 } }
        y.fill(0.0);
        fft.run(&mut x, &mut y);
        for i in 0..=h {
            let (g, t) = (a[i].clamp(-14.0, 6.0).exp(), b[i] + turn(j, i));
            let (c, s) = (g * t.cos(), g * t.sin());
            let r = x[i] * c - y[i] * s;
            let m = if i > 0 && i < h { x[i] * s + y[i] * c } else { 0.0 };
            x[i] = r;
            y[i] = -m;
            if i > 0 && i < h { x[n - i] = r; y[n - i] = m }
        }
        fft.run(&mut x, &mut y);
        for i in 0..n { acc[at + i] += x[i] / n as f64 * w[i]; sum[at + i] += w[i] * w[i] }
    }
    (0..len).map(|i| acc[h + i] / sum[h + i]).collect()
}

/// The numbers of each frame -> sound.
fn vocode(v: &[f32], rough: f64, seed: Option<u64>) -> Vec<f64> {
    let t_all = v.len() / OUT;
    let g = |t: usize, k: usize| v[t * OUT + k] as f64;
    let f0 = |t: usize| (200.0 * g(t, 0).exp()).clamp(50.0, 1100.0).ln();
    let (mut pulse, mut c) = (Vec::with_capacity(t_all * HOP), 0f64);
    for t in 0..t_all {
        let (a, b) = (f0(t), f0((t + 1).min(t_all - 1)));
        for i in 0..HOP {
            let f = (a + (b - a) * i as f64 / HOP as f64).exp();
            c += f / SR;
            c -= c.floor();
            let th = 2.0 * PI * c;
            let h = (0.47 * SR / f).max(1.0);
            let (n, d) = (h.floor(), 2.0 * (th / 2.0).sin());
            let s = if d.abs() < 1e-6 { n } else { ((n + 0.5) * th).sin() / d - 0.5 };
            pulse.push((s + (h - n) * ((n + 1.0) * th).cos()) * (2.0 / h).sqrt());
        }
    }
    let lift = |i: usize| if i == 0 { 2.0 } else { 1.0 / (1.0 + i as f64 / 4.0) };
    let mut rnd = Noise(seed.unwrap_or(0));
    let k: Vec<f64> = (1..=5).map(|i| 0.5 - 0.5 * (2.0 * PI * i as f64 / 7.0).cos()).collect();
    let norm = k.iter().map(|v| v * v).sum::<f64>().sqrt();
    let phase: Vec<f64> = if rough > 0.0 { rnd.gauss((2 * t_all + 8) * 257) } else { vec![] };
    let turn = |j: usize, i: usize| {
        if rough == 0.0 { return 0.0 }
        let ramp = ((i as f64 * SR / 512.0 - 500.0) / 1500.0).clamp(0.0, 1.0) * rough / norm;
        if ramp == 0.0 { 0.0 } else { (0..5).map(|q| k[q] * phase[(j + q) * 257 + i]).sum::<f64>() * ramp }
    };
    let mut out = shape(&pulse, 512, 128, |j, a| {
        let s = j.min(2 * t_all - 1);
        let (p, q) = (s >> 1, ((s + 1) >> 1).min(t_all - 1));
        for i in 0..80 { a[i] = 0.5 * (g(p, 1 + i) + g(q, 1 + i)) * lift(i) }
        for i in 0..16 { a[511 - i] = 0.5 * (g(p, 81 + i) + g(q, 81 + i)) * lift(i + 1) }
        a[0] += g(p, 97 + s % 2);
    }, turn);
    if seed.is_some() {
        let hiss = shape(&rnd.gauss(t_all * HOP), 256, 64, |j, a| {
            let s = j.min(4 * t_all - 1);
            let p = s >> 2;
            for i in 0..32 { a[i] = g(p, 99 + i) * lift(i) }
            a[0] += g(p, 131 + s % 4);
        }, |_, _| 0.0);
        out.iter_mut().zip(hiss).for_each(|(a, b)| *a += b);
    }
    out
}

impl Voice {
    pub fn open(b: &[u8]) -> Result<Self, String> {
        let bad = || "the voice file is broken".to_string();
        let n = u32::from_le_bytes(b.get(..4).ok_or_else(bad)?.try_into().unwrap()) as usize;
        let head: serde_json::Value = serde_json::from_slice(b.get(4..4 + n).ok_or_else(bad)?).map_err(|e| e.to_string())?;
        let (mut at, mut w) = (4 + n, HashMap::new());
        for t in head["t"].as_array().ok_or_else(bad)? {
            let shape: Vec<usize> = t[1].as_array().ok_or_else(bad)?.iter().map(|v| v.as_u64().unwrap_or(0) as usize).collect();
            let (size, bits, ax) = (shape.iter().product::<usize>(), t[2].as_u64().ok_or_else(bad)? as usize, t[3].as_u64().ok_or_else(bad)? as usize);
            let halves = |at: usize, n: usize| -> Result<Vec<f32>, String> { Ok(b.get(at..at + 2 * n).ok_or_else(bad)?.chunks_exact(2).map(|c| half(u16::from_le_bytes([c[0], c[1]]))).collect()) };
            let v = if bits == 16 { let v = halves(at, size)?; at += 2 * size; v } else {
                let ns = size / shape.get(ax).copied().filter(|n| *n > 0).ok_or_else(bad)?;
                let (s, per) = (halves(at, ns)?, shape[1..].iter().product::<usize>());
                at += 2 * ns;
                let raw = b.get(at..at + (size * bits).div_ceil(8)).ok_or_else(bad)?;
                at += raw.len();
                let m = (1usize << bits) - 1;
                (0..size).map(|i| { let p = i * bits; (((raw[p >> 3] as usize | (raw.get((p >> 3) + 1).copied().unwrap_or(0) as usize) << 8) >> (p & 7) & m) as f32 - m as f32 / 2.0) * s[if ax > 0 { i / per } else { i % ns }] }).collect()
            };
            w.insert(t[0].as_str().ok_or_else(bad)?.to_string(), v);
        }
        let c = |k: &str| head["cfg"][k].as_f64().ok_or_else(bad);
        let d = c("d")? as usize;
        let v = Self { d, ex: (d as f64 * c("ex")?) as usize, enc: (c("eb")? as usize, c("el")? as usize), dec: (c("db")? as usize, c("dl")? as usize), w };
        for k in ["tok", "pit", "v1", "v2", "pos", "dur", "durb", "out", "outb", "mean", "std", "enc.g", "enc.b", "dec.g", "dec.b"] { if !v.w.contains_key(k) { return Err(bad()) } }
        Ok(v)
    }

    /// The same few convolution blocks, used several times.
    fn flow(&self, name: &str, (blocks, loops): (usize, usize), mut h: Vec<f32>) -> Vec<f32> {
        let (d, w) = (self.d, |k: String| &self.w[&k]);
        let (g, c) = (w(format!("{name}.g")), w(format!("{name}.b")));
        let n = h.len() / d;
        for t in 0..blocks * loops {
            let (b, far) = (t % blocks, 1usize << (t / blocks % 3));
            let mut r = rms(&h, d);
            for row in r.chunks_exact_mut(d) { for j in 0..d { row[j] = row[j] * g[t * d + j] + c[t * d + j] } }
            let dw = w(format!("{name}.dw.{b}"));
            let turned: Vec<f32> = (0..7 * d).map(|i| dw[i % d * 7 + i / d]).collect();
            let mut y = vec![0f32; n * d];
            for (i, to) in y.chunks_exact_mut(d).enumerate() {
                for k in 0..7 {
                    let s = i + k * far;
                    if s < 3 * far || s - 3 * far >= n { continue }
                    let s = s - 3 * far;
                    for ((o, a), b) in to.iter_mut().zip(&r[s * d..(s + 1) * d]).zip(&turned[k * d..(k + 1) * d]) { *o += a * b }
                }
            }
            let mut a = product(&y, d, w(format!("{name}.w1.{b}")), self.ex);
            a.iter_mut().for_each(|v| *v = v.max(0.0));
            for (o, v) in h.iter_mut().zip(product(&a, self.ex, w(format!("{name}.w2.{b}")), d)) { *o += v }
        }
        rms(&h, d)
    }

    /// Symbols and pitches (layout ja-l1-1, after devoicing) -> 24 kHz sound. Without a seed there is no breath: for checks.
    pub fn sound(&self, ids: &[usize], pitch: &[usize], o: &Say, breath: bool) -> Result<Vec<f32>, String> {
        let (d, w) = (self.d, |k: &str| &self.w[k]);
        if ids.is_empty() || ids.len() != pitch.len() || ids.iter().any(|i| *i >= w("tok").len() / d) || pitch.iter().any(|p| *p > 3) || o.voice > 3 { return Err("symbols out of range".into()) }
        if !(0.25..=4.0).contains(&o.speed) { return Err("speed is from 0.25 to 4".into()) }
        let row = |k: &str, i: usize| &w(k)[i * d..(i + 1) * d];
        let mut h = Vec::with_capacity(ids.len() * d);
        for (i, p) in ids.iter().zip(pitch) { h.extend(row("tok", *i).iter().zip(row("pit", *p)).zip(row("v1", o.voice)).map(|((a, b), c)| a + b + c)) }
        let e = self.flow("enc", self.enc, rms(&h, d));
        let u = product(&e, d, w("dur"), 2);
        let (mut x, mut ends) = (vec![], (0usize, 0usize));
        for (i, id) in ids.iter().enumerate() {
            let on = matches!(id, 1 | 2 | 4) || *id >= 8 || u[i * 2 + 1] + w("durb")[1] > 0.0;
            let t = if on { (((u[i * 2] + w("durb")[0]).clamp(0.0, 6.0).exp_m1() / o.speed).round() as usize).max(1) } else { 0 };
            for k in 0..t {
                let r = (k as f32 + 0.5) / t as f32;
                let f = [r, 1.0 - r, (t as f32).ln_1p() / 4.0, k.min(t - 1 - k).min(8) as f32 / 8.0];
                for j in 0..d { x.push(e[i * d + j] + row("v2", o.voice)[j] + (0..4).map(|q| f[q] * w("pos")[q * d + j]).sum::<f32>()) }
            }
            if i == 0 { ends.0 = t }
            ends.1 = t;
        }
        let h = self.flow("dec", self.dec, rms(&x, d));
        let mut v = product(&h, d, w("out"), OUT);
        let (outb, std, mean) = (w("outb"), w("std"), w("mean"));
        for r in v.chunks_exact_mut(OUT) {
            for k in 0..OUT { r[k] = (r[k] + outb[k]) * std[k] + mean[k] }
            r[0] = MID[o.voice] + (r[0] - MID[o.voice]) * o.range + o.shift * std::f32::consts::LN_2 / 12.0;
        }
        let y = vocode(&v, if o.voice == 0 && breath { 1.2 } else { 0.0 }, breath.then_some(o.seed));
        let n = y.len() as f64;
        let fade = |z: f64| 0.5 - 0.5 * (PI * z.clamp(0.0, 1.0)).cos();
        let (a, b) = ((ends.0 * HOP) as f64 / 4.0, (ends.1 * HOP) as f64 / 4.0);
        Ok(y.iter().enumerate().map(|(i, v)| (v * fade((i as f64 - a) / a) * fade((n - b - i as f64) / b)) as f32).collect())
    }
}
