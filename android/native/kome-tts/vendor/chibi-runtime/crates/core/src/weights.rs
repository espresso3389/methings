//! Tensors as a GGUF file stores them. F16, Q8_0 and Q4_1 matrices stay in their blocks and are expanded to float32 a few
//! values at a time where they are used, so the file must outlive every `Weights` taken from it.

pub(crate) const F32: u32 = 0;
pub(crate) const F16: u32 = 1;
pub(crate) const Q4_1: u32 = 3;
pub(crate) const Q8_0: u32 = 8;
pub(crate) const BLOCK: usize = 32;

#[derive(Clone, Copy)]
pub enum Weights<'a> {
    F32(&'a [f32]),
    F16(&'a [u8]),
    Q8(&'a [u8]),
    Q4(&'a [u8]),
}

impl<'a> Weights<'a> {
    /// Values `start..start + count` in row-major order.
    pub fn values(&self, start: usize, count: usize, out: &mut [f32]) {
        match self {
            Weights::F32(data) => out[..count].copy_from_slice(&data[start..start + count]),
            Weights::F16(raw) => {
                for (k, o) in out[..count].iter_mut().enumerate() {
                    *o = half_at(raw, 2 * (start + k));
                }
            }
            Weights::Q8(raw) => {
                let mut k = 0;
                while k < count {
                    let (block, within) = ((start + k) / BLOCK, (start + k) % BLOCK);
                    let take = (BLOCK - within).min(count - k);
                    let b = &raw[34 * block..34 * block + 34];
                    let d = half_at(b, 0);
                    for j in 0..take {
                        out[k + j] = f32::from(b[2 + within + j] as i8) * d;
                    }
                    k += take;
                }
            }
            Weights::Q4(raw) => {
                let mut k = 0;
                while k < count {
                    let (block, within) = ((start + k) / BLOCK, (start + k) % BLOCK);
                    let take = (BLOCK - within).min(count - k);
                    let b = &raw[20 * block..20 * block + 20];
                    let (d, m) = (half_at(b, 0), half_at(b, 2));
                    for j in 0..take {
                        let v = within + j;
                        let q = if v < 16 { b[4 + v] & 15 } else { b[4 + v - 16] >> 4 };
                        out[k + j] = f32::from(q) * d + m;
                    }
                    k += take;
                }
            }
        }
    }

    /// Sixteen values from `start`, a multiple of 16. They lie in one half of a block, so the loop has a fixed length and no
    /// branch, which the compiler turns into SIMD.
    #[inline(always)]
    pub fn values16(&self, start: usize, out: &mut [f32]) {
        let out: &mut [f32; 16] = (&mut out[..16]).try_into().unwrap();
        match self {
            Weights::Q8(raw) => {
                let (block, half) = (start / BLOCK, (start % BLOCK) / 16);
                let b = &raw[34 * block..34 * block + 34];
                let d = half_at(b, 0);
                let q: &[u8; 16] = b[2 + 16 * half..18 + 16 * half].try_into().unwrap();
                for j in 0..16 {
                    out[j] = f32::from(q[j] as i8) * d;
                }
            }
            Weights::Q4(raw) => {
                let (block, half) = (start / BLOCK, (start % BLOCK) / 16);
                let b = &raw[20 * block..20 * block + 20];
                let (d, m) = (half_at(b, 0), half_at(b, 2));
                let q: &[u8; 16] = b[4..20].try_into().unwrap();
                let shift = 4 * half as u32;
                for j in 0..16 {
                    out[j] = f32::from((q[j] >> shift) & 15) * d + m;
                }
            }
            _ => self.values(start, 16, out),
        }
    }

    pub fn as_f32(&self) -> Option<&'a [f32]> {
        match *self {
            Weights::F32(data) => Some(data),
            _ => None,
        }
    }

    pub fn kind(&self) -> &'static str {
        match self {
            Weights::F32(_) => "f32",
            Weights::F16(_) => "f16",
            Weights::Q8(_) => "q8",
            Weights::Q4(_) => "q4",
        }
    }
}

pub fn half(bits: u16) -> f32 {
    let negative = bits & 0x8000 != 0;
    let exponent = u32::from((bits >> 10) & 0x1f);
    let mantissa = u32::from(bits & 0x3ff);
    let sign = if negative { 0x8000_0000 } else { 0 };
    match exponent {
        0 => {
            let magnitude = mantissa as f32 * f32::from_bits(0x3380_0000);
            if negative { -magnitude } else { magnitude }
        }
        31 => f32::from_bits(sign | 0x7f80_0000 | (mantissa << 13)),
        _ => f32::from_bits(sign | ((exponent + 112) << 23) | (mantissa << 13)),
    }
}

pub(crate) fn half_at(bytes: &[u8], at: usize) -> f32 {
    half(u16::from_le_bytes([bytes[at], bytes[at + 1]]))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Whole tensors, computed as ggml computes them.
    fn decode(kind: u32, raw: &[u8]) -> Vec<f32> {
        match kind {
            F16 => raw.chunks_exact(2).map(|b| half(u16::from_le_bytes([b[0], b[1]]))).collect(),
            Q8_0 => raw.chunks_exact(34).flat_map(|block| {
                let d = half_at(block, 0);
                block[2..].iter().map(move |&q| f32::from(q as i8) * d)
            }).collect(),
            Q4_1 => raw.chunks_exact(20).flat_map(|block| {
                let (d, m) = (half_at(block, 0), half_at(block, 2));
                let low = block[4..].iter().map(move |&q| f32::from(q & 15) * d + m);
                let high = block[4..].iter().map(move |&q| f32::from(q >> 4) * d + m);
                low.chain(high)
            }).collect(),
            _ => unreachable!(),
        }
    }

    #[test]
    fn any_range_gives_the_decoded_values() {
        let bytes = |n: usize| (0..n).map(|i| (i * 37 + 11) as u8).collect::<Vec<u8>>();
        let mut q8 = bytes(68);
        q8[0..2].copy_from_slice(&[0x00, 0x38]);
        q8[34..36].copy_from_slice(&[0x00, 0xb4]);
        let mut q4 = bytes(40);
        q4[0..4].copy_from_slice(&[0x00, 0x34, 0x00, 0xbc]);
        q4[20..24].copy_from_slice(&[0x00, 0x30, 0x00, 0x3c]);
        let f16: Vec<u8> = (0..64u16).flat_map(|i| (0x3000 + 97 * i).to_le_bytes()).collect();
        for (kind, raw, weights) in [(Q8_0, &q8, Weights::Q8(&q8)), (Q4_1, &q4, Weights::Q4(&q4)), (F16, &f16, Weights::F16(&f16))] {
            let all = decode(kind, raw);
            assert_eq!(all.len(), 64);
            for (start, count) in [(0, 64), (0, 16), (16, 16), (32, 32), (5, 40), (31, 2), (48, 16)] {
                let mut out = vec![f32::NAN; count];
                weights.values(start, count, &mut out);
                assert_eq!(out, all[start..start + count], "kind {kind}, values {start}..{}", start + count);
            }
            for start in [0, 16, 32, 48] {
                let mut out = [f32::NAN; 16];
                weights.values16(start, &mut out);
                assert_eq!(out[..], all[start..start + 16], "kind {kind}, 16 values from {start}");
            }
        }
    }

    #[test]
    fn blocks_give_their_values_in_order() {
        let mut q8 = vec![0x00, 0x38, 0, 1, 0xff, 127, 0x81];
        q8.resize(34, 0);
        assert_eq!(&decode(Q8_0, &q8)[..5], &[0.0, 0.5, -0.5, 63.5, -63.5]);
        let mut q4 = vec![0x00, 0x34, 0x00, 0xbc];
        q4.extend((0..16u8).map(|j| j | ((15 - j) << 4)));
        let expected: Vec<f32> = (0..16).map(|j| j as f32 * 0.25 - 1.0).chain((0..16).map(|j| (15 - j) as f32 * 0.25 - 1.0)).collect();
        assert_eq!(decode(Q4_1, &q4), expected);
    }
}
