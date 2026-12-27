//! ChibiYomi of chibi-yomi's model.py, one sentence at a time as infer.py's Reader reads it, computed as PyTorch computes it:
//!
//! 1. A character Transformer (norm_first, ReLU) gives each character a vector.
//! 2. The reading head spreads each character over K slots, runs a slot Transformer and an output layer, and reads the
//!    kana greedily as CTC does.
//! 3. The kana of words whose readings are given take the place of those read for their characters (words.py's
//!    take_kana). The kana are split into morae, and the accent head, a Transformer decoder over the morae
//!    that attends to the characters, gives each mora whether the pitch falls after it, the boundary after it and whether
//!    it is long.
//! 4. The given accents take the place of the accent head's (take_accents), and the readings are put together as text.py's assemble does: no mark for a flat phrase, a final ' for a fall after
//!    the phrase's last mora.
use std::collections::HashMap;

use chibi_core::gguf::{Gguf, Tensor, shape_text};
use chibi_core::integer::Matrix;
use chibi_core::linear::accumulate;
use chibi_core::ops::{add, argmax, layer_norm, normed};
use chibi_core::weights::Weights;

use crate::layout;
use crate::ops::softmax;
use crate::words::{Answers, Span, split_moras, take_kana};

const MARKS: [char; 4] = ['\'', '/', '_', '？'];

pub struct Output {
    /// The readings with their marks: ' after a mora the pitch falls after, / and _ between phrases.
    pub tokens: String,
    /// The kana alone.
    pub reading: String,
    /// Whether each mora is long.
    pub long: Vec<bool>,
}

/// What `read` computes on the way, for the check against chibi-yomi's Reader.
#[derive(Default)]
pub struct Stages {
    /// The id of each character.
    pub chars: Vec<usize>,
    /// The character Transformer's output [t, d].
    pub encoded: Vec<f32>,
    /// The reading head's logits [t·k, tokens], before the log-softmax.
    pub logits: Vec<f32>,
    /// The kana the greedy CTC reads, without marks, with those of the spans put in, and the bytes of it that each span's
    /// are, with its accent.
    pub reading: String,
    pub places: Vec<(usize, usize)>,
    pub accents: Vec<Option<usize>>,
    pub moras: Vec<String>,
    pub mora_ids: Vec<usize>,
    /// The accent head's logits for each mora: whether the pitch falls after it [u, 2], the boundary after it
    /// [u, boundaries] and whether it is long [u, 2].
    pub fall: Vec<f32>,
    pub boundary: Vec<f32>,
    pub long: Vec<f32>,
}

struct Linear<'a> {
    w: Matrix<'a>,
    b: Option<&'a [f32]>,
    inputs: usize,
    outputs: usize,
}

impl Linear<'_> {
    fn apply(&self, x: &[f32], rows: usize) -> Vec<f32> {
        self.w.apply(x, self.b, rows, self.inputs, self.outputs)
    }
}

struct Norm<'a> {
    w: &'a [f32],
    b: &'a [f32],
}

impl Norm<'_> {
    fn of(&self, x: &[f32]) -> Vec<f32> {
        normed(x, self.w, self.b)
    }
}

/// nn.MultiheadAttention. `qkv` is in_proj as stored; `q` and `kv` are its rows for the queries and for the keys and
/// values, for attending to another sequence.
struct Attention<'a> {
    qkv: Linear<'a>,
    q: Linear<'a>,
    kv: Linear<'a>,
    out: Linear<'a>,
    heads: usize,
}

impl Attention<'_> {
    /// Multi-head attention of x [n, d] over `memory` [m, d], or over x itself.
    fn apply(&self, x: &[f32], n: usize, memory: Option<(&[f32], usize)>) -> Vec<f32> {
        let d = self.out.outputs;
        let dh = d / self.heads;
        // The queries, and the keys followed by the values, of each row, with the distance between rows.
        let (own, other);
        let (q, q_stride, kv, kv_stride, m): (&[f32], usize, &[f32], usize, usize) = match memory {
            None => {
                own = self.qkv.apply(x, n);
                (&own, 3 * d, &own[d..], 3 * d, n)
            }
            Some((source, m)) => {
                own = self.q.apply(x, n);
                other = self.kv.apply(source, m);
                (&own, d, &other, 2 * d, m)
            }
        };
        let mut out = vec![0f32; n * d];
        let scale = 1.0 / (dh as f32).sqrt();
        let mut qh = vec![0f32; n * dh];
        let mut kt = vec![0f32; dh * m];
        let mut vh = vec![0f32; m * dh];
        for head in 0..self.heads {
            let at = head * dh;
            for i in 0..n {
                qh[i * dh..(i + 1) * dh].copy_from_slice(&q[i * q_stride + at..i * q_stride + at + dh]);
            }
            for j in 0..m {
                let row = &kv[j * kv_stride..];
                for c in 0..dh {
                    kt[c * m + j] = row[at + c];
                }
                vh[j * dh..(j + 1) * dh].copy_from_slice(&row[d + at..d + at + dh]);
            }
            let mut scores = vec![0f32; n * m];
            accumulate(&qh, &kt, n, dh, m, &mut scores);
            for row in scores.chunks_exact_mut(m) {
                softmax(row, scale);
            }
            let mut oh = vec![0f32; n * dh];
            accumulate(&scores, &vh, n, m, dh, &mut oh);
            for i in 0..n {
                out[i * d + at..i * d + at + dh].copy_from_slice(&oh[i * dh..(i + 1) * dh]);
            }
        }
        self.out.apply(&out, n)
    }
}

/// TransformerEncoderLayer or, with `cross`, TransformerDecoderLayer, both with norm_first and ReLU.
struct Layer<'a> {
    norm1: Norm<'a>,
    self_attn: Attention<'a>,
    /// The decoder's norm2 and its attention to the characters.
    cross: Option<(Norm<'a>, Attention<'a>)>,
    /// norm2 of an encoder layer, norm3 of a decoder layer.
    ff_norm: Norm<'a>,
    linear1: Linear<'a>,
    linear2: Linear<'a>,
}

impl Layer<'_> {
    fn apply(&self, x: &mut [f32], n: usize, memory: Option<(&[f32], usize)>) {
        let a = self.self_attn.apply(&self.norm1.of(x), n, None);
        add(x, &a);
        if let Some((norm, attention)) = &self.cross {
            let c = attention.apply(&norm.of(x), n, memory);
            add(x, &c);
        }
        let mut h = self.linear1.apply(&self.ff_norm.of(x), n);
        for v in h.iter_mut() {
            *v = v.max(0.0);
        }
        let f = self.linear2.apply(&h, n);
        add(x, &f);
    }
}

struct Lookup<'g, 'a> {
    tensors: &'g HashMap<String, Tensor<'a>>,
}

impl<'a> Lookup<'_, 'a> {
    fn tensor(&self, name: &str, shape: &[usize]) -> Result<Weights<'a>, String> {
        let t = self.tensors.get(name).ok_or_else(|| format!("the model has no tensor {name}"))?;
        if t.shape != shape {
            return Err(format!("{name} has shape {}, expected {}", shape_text(&t.shape), shape_text(shape)));
        }
        Ok(t.weights)
    }

    fn f32(&self, name: &str, shape: &[usize]) -> Result<&'a [f32], String> {
        self.tensor(name, shape)?.as_f32().ok_or_else(|| format!("{name} is not float32"))
    }

    /// A matrix stored as [outputs, inputs], and its bias.
    fn linear(&self, name: &str, inputs: usize, outputs: usize) -> Result<Linear<'a>, String> {
        Ok(Linear {
            w: Matrix::new(self.tensor(&format!("{name}.weight"), &[outputs, inputs])?, outputs, inputs),
            b: Some(self.f32(&format!("{name}.bias"), &[outputs])?),
            inputs,
            outputs,
        })
    }

    fn norm(&self, name: &str, d: usize) -> Result<Norm<'a>, String> {
        Ok(Norm { w: self.f32(&format!("{name}.weight"), &[d])?, b: self.f32(&format!("{name}.bias"), &[d])? })
    }

    fn attention(&self, name: &str, d: usize, heads: usize) -> Result<Attention<'a>, String> {
        let w = self.tensor(&format!("{name}.in_proj_weight"), &[3 * d, d])?;
        let b = self.f32(&format!("{name}.in_proj_bias"), &[3 * d])?;
        let part = |from: usize, to: usize| Linear { w: Matrix::new(rows(&w, from, to, d), to - from, d), b: Some(&b[from..to]), inputs: d, outputs: to - from };
        Ok(Attention { qkv: part(0, 3 * d), q: part(0, d), kv: part(d, 3 * d), out: self.linear(&format!("{name}.out_proj"), d, d)?, heads })
    }

    fn layer(&self, name: &str, d: usize, heads: usize, ff: usize, decoder: bool) -> Result<Layer<'a>, String> {
        let cross = if decoder {
            Some((self.norm(&format!("{name}.norm2"), d)?, self.attention(&format!("{name}.multihead_attn"), d, heads)?))
        } else {
            None
        };
        Ok(Layer {
            norm1: self.norm(&format!("{name}.norm1"), d)?,
            self_attn: self.attention(&format!("{name}.self_attn"), d, heads)?,
            cross,
            ff_norm: self.norm(&format!("{name}.{}", if decoder { "norm3" } else { "norm2" }), d)?,
            linear1: self.linear(&format!("{name}.linear1"), d, ff)?,
            linear2: self.linear(&format!("{name}.linear2"), ff, d)?,
        })
    }
}

/// Rows `from..to` of a [rows, width] matrix. A quantized matrix's rows hold whole blocks, as convert.py stores only
/// matrices whose width is a multiple of 32 that way.
fn rows<'a>(w: &Weights<'a>, from: usize, to: usize, width: usize) -> Weights<'a> {
    let (a, b) = (from * width, to * width);
    match *w {
        Weights::F32(data) => Weights::F32(&data[a..b]),
        Weights::F16(raw) => Weights::F16(&raw[2 * a..2 * b]),
        Weights::Q8(raw) => Weights::Q8(&raw[34 * a / 32..34 * b / 32]),
        Weights::Q4(raw) => Weights::Q4(&raw[20 * a / 32..20 * b / 32]),
    }
}

/// Row `index` of an embedding [rows, width].
fn row(w: &Weights, index: usize, width: usize, out: &mut [f32]) {
    w.values(index * width, width, out);
}

fn index(list: &[String], name: &str, what: &str) -> Result<usize, String> {
    list.iter().position(|s| s == name).ok_or_else(|| format!("the {what} have no {name}"))
}

pub struct Model<'a> {
    d: usize,
    k: usize,
    max_chars: usize,
    max_moras: usize,
    /// embed.0 [chars, emb], widened to d by embed.1.
    embed: Weights<'a>,
    widen: Linear<'a>,
    pos: Weights<'a>,
    encoder: Vec<Layer<'a>>,
    expand: Linear<'a>,
    slot: Weights<'a>,
    slot_encoder: Vec<Layer<'a>>,
    norm: Norm<'a>,
    out: Linear<'a>,
    accent_embed: Weights<'a>,
    accent_pos: Weights<'a>,
    decoder: Vec<Layer<'a>>,
    accent_norm: Norm<'a>,
    fall: Linear<'a>,
    boundary: Linear<'a>,
    long: Linear<'a>,
    chars: HashMap<char, usize>,
    unknown_char: usize,
    tokens: Vec<String>,
    moras: HashMap<String, usize>,
    unknown_mora: usize,
    boundaries: Vec<String>,
    /// The index in `boundaries` of the one between accent phrases.
    phrase: usize,
}

impl<'a> Model<'a> {
    pub fn new(g: &Gguf<'a>) -> Result<Model<'a>, String> {
        g.require_layout(layout::ARCH, layout::LAYOUT)?;
        let int = |name: &str| g.usize(&layout::key(name));
        let (layers, slot_layers, accent_layers) = (int("layers")?, int("slot_layers")?, int("accent_layers")?);
        g.require_tensors(&layout::tensors(layers, slot_layers, accent_layers))?;
        layout::require_fixed(g)?;
        let (d, emb, heads, k) = (int("d")?, int("emb")?, int("heads")?, int("k")?);
        let (max_chars, max_moras) = (int("max_chars")?, int("accent_max_moras")?);
        let chars = g.strings(&layout::key("chars"))?;
        let tokens = g.strings(&layout::key("tokens"))?;
        let moras = g.strings(&layout::key("moras"))?;
        let boundaries = g.strings(&layout::key("boundaries"))?;
        let l = Lookup { tensors: &g.tensors };
        let stack = |name: &str, count: usize, ff: usize, decoder: bool| {
            (0..count).map(|i| l.layer(&format!("{name}.layers.{i}"), d, heads, ff, decoder)).collect::<Result<Vec<_>, String>>()
        };
        let (ff, accent_ff) = (int("ff")?, int("accent_ff")?);
        Ok(Model {
            embed: l.tensor("embed.0.weight", &[chars.len(), emb])?,
            widen: Linear { w: Matrix::new(l.tensor("embed.1.weight", &[d, emb])?, d, emb), b: None, inputs: emb, outputs: d },
            pos: l.tensor("pos.weight", &[max_chars, d])?,
            encoder: stack("encoder", layers, ff, false)?,
            expand: l.linear("expand", d, k * d)?,
            slot: l.tensor("slot.weight", &[k, d])?,
            slot_encoder: stack("slot_encoder", slot_layers, ff, false)?,
            norm: l.norm("norm", d)?,
            out: l.linear("out", d, tokens.len())?,
            accent_embed: l.tensor("accent.embed.weight", &[moras.len(), d])?,
            accent_pos: l.tensor("accent.pos.weight", &[max_moras, d])?,
            decoder: stack("accent.decoder", accent_layers, accent_ff, true)?,
            accent_norm: l.norm("accent.norm", d)?,
            fall: l.linear("accent.fall", d, 2)?,
            boundary: l.linear("accent.boundary", d, boundaries.len())?,
            long: l.linear("accent.long", d, 2)?,
            unknown_char: index(&chars, "<unk>", "characters")?,
            chars: chars.iter().enumerate()
                .filter_map(|(i, c)| { let mut it = c.chars(); match (it.next(), it.next()) { (Some(ch), None) => Some((ch, i)), _ => None } })
                .collect(),
            tokens,
            unknown_mora: index(&moras, "<unk>", "morae")?,
            moras: moras.into_iter().enumerate().map(|(i, m)| (m, i)).collect(),
            phrase: index(&boundaries, "/", "boundaries")?,
            boundaries,
            d,
            k,
            max_chars,
            max_moras,
        })
    }

    /// The readings of a text in NFKC, with those of `spans` as they are given; an error for a text or reading longer than
    /// the model's positions.
    pub fn read(&self, text: &str, spans: &[Span]) -> Result<Output, String> {
        self.stages(text, spans).map(|s| self.output(s))
    }

    /// The readings put together from the stages, as text.py's assemble does.
    pub fn output(&self, s: Stages) -> Output {
        let (u, n_bound) = (s.moras.len(), self.boundary.outputs);
        let mut answers = Answers {
            falls: s.fall.chunks_exact(2).map(|row| argmax(row) == 1).collect(),
            bounds: s.boundary.chunks_exact(n_bound).map(argmax).collect(),
            long: s.long.chunks_exact(2).map(|row| argmax(row) == 1).collect(),
        };
        answers.take_accents(&s.moras, &s.places, &s.accents, self.phrase);
        let mut tokens = String::new();
        for (j, mora) in s.moras.iter().enumerate() {
            tokens.push_str(mora);
            if answers.falls[j] {
                tokens.push('\'');
            }
            if j + 1 < u {
                tokens.push_str(&self.boundaries[answers.bounds[j]]);
            }
        }
        Output { tokens, reading: s.reading, long: answers.long }
    }

    /// What `read` computes before it puts the readings together.
    pub fn stages(&self, text: &str, spans: &[Span]) -> Result<Stages, String> {
        let d = self.d;
        let chars: Vec<usize> = text.chars().map(|c| *self.chars.get(&c).unwrap_or(&self.unknown_char)).collect();
        let t = chars.len();
        if t > self.max_chars {
            return Err(format!("a sentence of {t} characters is longer than the model's {}", self.max_chars));
        }
        if t == 0 {
            return Ok(Stages::default());
        }
        let emb = self.widen.inputs;
        let mut rows = vec![0f32; t * emb];
        for (i, &c) in chars.iter().enumerate() {
            row(&self.embed, c, emb, &mut rows[i * emb..(i + 1) * emb]);
        }
        let mut x = self.widen.apply(&rows, t);
        let mut position = vec![0f32; d];
        for i in 0..t {
            row(&self.pos, i, d, &mut position);
            add(&mut x[i * d..(i + 1) * d], &position);
        }
        for layer in &self.encoder {
            layer.apply(&mut x, t, None);
        }
        let logits = self.kana_logits(&x, t);
        let (reading, places) = take_kana(&self.ctc(&logits), spans);
        let accents = spans.iter().map(|s| s.accent).collect();
        let moras = split_moras(&reading);
        let u = moras.len();
        if u > self.max_moras {
            return Err(format!("a reading of {u} morae is longer than the model's {}", self.max_moras));
        }
        let mora_ids: Vec<usize> = moras.iter().map(|m| *self.moras.get(m).unwrap_or(&self.unknown_mora)).collect();
        let (fall, boundary, long) = if u == 0 { Default::default() } else { self.accent(&mora_ids, &x, t) };
        Ok(Stages { chars, encoded: x, logits, reading, places, accents, moras, mora_ids, fall, boundary, long })
    }

    /// The accent head's logits of falls, boundaries and long morae for the morae `ids`, attending to the characters'
    /// vectors x [t, d].
    fn accent(&self, ids: &[usize], x: &[f32], t: usize) -> (Vec<f32>, Vec<f32>, Vec<f32>) {
        let (d, u) = (self.d, ids.len());
        let mut z = vec![0f32; u * d];
        let mut position = vec![0f32; d];
        for (j, &id) in ids.iter().enumerate() {
            row(&self.accent_embed, id, d, &mut z[j * d..(j + 1) * d]);
            row(&self.accent_pos, j, d, &mut position);
            add(&mut z[j * d..(j + 1) * d], &position);
        }
        for layer in &self.decoder {
            layer.apply(&mut z, u, Some((x, t)));
        }
        layer_norm(&mut z, self.accent_norm.w, self.accent_norm.b);
        (self.fall.apply(&z, u), self.boundary.apply(&z, u), self.long.apply(&z, u))
    }

    /// The reading head's logits [t·k, tokens] for the characters' vectors x [t, d].
    fn kana_logits(&self, x: &[f32], t: usize) -> Vec<f32> {
        let (d, k) = (self.d, self.k);
        let mut y = self.expand.apply(x, t);
        let mut slots = vec![0f32; k * d];
        for s in 0..k {
            row(&self.slot, s, d, &mut slots[s * d..(s + 1) * d]);
        }
        for r in 0..t * k {
            add(&mut y[r * d..(r + 1) * d], &slots[(r % k) * d..(r % k + 1) * d]);
        }
        for layer in &self.slot_encoder {
            layer.apply(&mut y, t * k, None);
        }
        layer_norm(&mut y, self.norm.w, self.norm.b);
        self.out.apply(&y, t * k)
    }

    /// The kana of `Stages::logits`, each with the index of its character (added for kome-tts).
    pub fn aligned(&self, logits: &[f32]) -> Vec<(String, usize)> {
        self.ctc(logits).into_iter().map(|(k, i)| (k.to_string(), i)).collect()
    }

    /// The kana of the likeliest token of each slot, without repeats, blanks and marks, each with the index of the
    /// character its first slot is of.
    fn ctc(&self, logits: &[f32]) -> Vec<(&str, usize)> {
        let mut kana = Vec::new();
        let mut previous = 0;
        for (at, slot) in logits.chunks_exact(self.tokens.len()).enumerate() {
            let best = argmax(slot);
            if best != previous && best != 0 && !self.tokens[best].contains(MARKS) {
                kana.push((self.tokens[best].as_str(), at / self.k));
            }
            previous = best;
        }
        kana
    }
}
