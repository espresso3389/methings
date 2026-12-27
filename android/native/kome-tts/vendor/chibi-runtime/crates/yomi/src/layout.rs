//! Layout 2 of chibi-yomi's file, as reference/yomi/convert.py writes it: every constant of the checkpoint's config.json
//! that the computation uses as a typed key under `chibi-yomi.`, and every tensor under its checkpoint name. Matrices are
//! [outputs, inputs], the attention's q, k and v together in in_proj_weight [3d, d]; embeddings are [rows, width]. The
//! output layers (out, accent.fall, accent.boundary, accent.long) are float32.
use chibi_core::gguf::Gguf;

pub const ARCH: &str = "chibi-yomi";
pub const LAYOUT: u32 = 2;
/// The layout of layer 1 that `layer1::layer1` writes.
pub const LAYER1: &str = "ja-l1-1";

pub fn key(name: &str) -> String {
    format!("{ARCH}.{name}")
}

/// Every tensor of a model with these layer counts.
pub fn tensors(layers: usize, slot_layers: usize, accent_layers: usize) -> Vec<String> {
    let pair = |name: &str| [format!("{name}.weight"), format!("{name}.bias")];
    let attention = |name: &str| {
        [format!("{name}.in_proj_weight"), format!("{name}.in_proj_bias"), format!("{name}.out_proj.weight"),
         format!("{name}.out_proj.bias")]
    };
    let mut names: Vec<String> = ["embed.0.weight", "embed.1.weight", "pos.weight", "slot.weight", "accent.embed.weight",
                                  "accent.pos.weight"].map(String::from).into();
    for part in ["expand", "norm", "out", "accent.norm", "accent.fall", "accent.boundary", "accent.long"] {
        names.extend(pair(part));
    }
    for (stack, count, decoder) in [("encoder", layers, false), ("slot_encoder", slot_layers, false),
                                    ("accent.decoder", accent_layers, true)] {
        for k in 0..count {
            let p = format!("{stack}.layers.{k}");
            names.extend(attention(&format!("{p}.self_attn")));
            for part in ["linear1", "linear2", "norm1", "norm2"] {
                names.extend(pair(&format!("{p}.{part}")));
            }
            if decoder {
                names.extend(attention(&format!("{p}.multihead_attn")));
                names.extend(pair(&format!("{p}.norm3")));
            }
        }
    }
    names
}

/// Constants this runtime computes with fixed values: the file must give the same.
pub fn require_fixed(g: &Gguf) -> Result<(), String> {
    for (name, want) in [("activation", "relu"), ("layout", LAYER1)] {
        let got = g.str(&key(name))?;
        if got != want {
            return Err(format!("{} is {got}; this runtime computes with {want}", key(name)));
        }
    }
    let eps = g.f32(&key("layer_norm_eps"))?;
    if eps != 1e-5 {
        return Err(format!("{} is {eps}; this runtime computes with 1e-5", key("layer_norm_eps")));
    }
    Ok(())
}
