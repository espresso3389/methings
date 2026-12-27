//! Element-wise and row-wise operations over row-major [rows, width] arrays.
use crate::fastmath;

pub fn layer_norm(x: &mut [f32], weight: &[f32], bias: &[f32]) {
    let width = weight.len();
    #[cfg(all(target_arch = "wasm32", target_feature = "simd128"))]
    let x = if width.is_multiple_of(4) {
        let mut quads = x.chunks_exact_mut(4 * width);
        for rows in &mut quads {
            unsafe { layer_norm4(rows, weight, bias) };
        }
        quads.into_remainder()
    } else {
        x
    };
    for row in x.chunks_exact_mut(width) {
        let mean = row.iter().sum::<f32>() / width as f32;
        let variance = row.iter().map(|v| (v - mean) * (v - mean)).sum::<f32>() / width as f32;
        let scale = 1.0 / (variance + 1e-5).sqrt();
        for ((v, w), b) in row.iter_mut().zip(weight).zip(bias) {
            *v = (*v - mean) * scale * w + b;
        }
    }
}

/// `layer_norm` of four rows, one in each lane while the means and variances are added, so that each row adds its
/// values in the same order as the scalar loop does (Rust's float sum starts at -0.0).
#[cfg(all(target_arch = "wasm32", target_feature = "simd128"))]
unsafe fn layer_norm4(rows: &mut [f32], weight: &[f32], bias: &[f32]) {
    use core::arch::wasm32::*;
    let width = weight.len();
    assert!(rows.len() == 4 * width && bias.len() == width);
    let p = rows.as_mut_ptr();
    // Values i..i + 4 of the four rows, as four vectors of one value of each row.
    let columns = |i: usize| unsafe {
        let r: [v128; 4] = std::array::from_fn(|l| v128_load(p.add(l * width + i).cast()));
        let (a, b) = (i32x4_shuffle::<0, 4, 1, 5>(r[0], r[1]), i32x4_shuffle::<2, 6, 3, 7>(r[0], r[1]));
        let (c, d) = (i32x4_shuffle::<0, 4, 1, 5>(r[2], r[3]), i32x4_shuffle::<2, 6, 3, 7>(r[2], r[3]));
        [i32x4_shuffle::<0, 1, 4, 5>(a, c), i32x4_shuffle::<2, 3, 6, 7>(a, c), i32x4_shuffle::<0, 1, 4, 5>(b, d),
         i32x4_shuffle::<2, 3, 6, 7>(b, d)]
    };
    let n = f32x4_splat(width as f32);
    let mut sum = f32x4_splat(-0.0);
    for i in (0..width).step_by(4) {
        for c in columns(i) {
            sum = f32x4_add(sum, c);
        }
    }
    let mean = f32x4_div(sum, n);
    let mut squares = f32x4_splat(-0.0);
    for i in (0..width).step_by(4) {
        for c in columns(i) {
            let d = f32x4_sub(c, mean);
            squares = f32x4_add(squares, f32x4_mul(d, d));
        }
    }
    let scale = f32x4_div(f32x4_splat(1.0), f32x4_sqrt(f32x4_add(f32x4_div(squares, n), f32x4_splat(1e-5))));
    let means = [f32x4_extract_lane::<0>(mean), f32x4_extract_lane::<1>(mean), f32x4_extract_lane::<2>(mean), f32x4_extract_lane::<3>(mean)];
    let scales = [f32x4_extract_lane::<0>(scale), f32x4_extract_lane::<1>(scale), f32x4_extract_lane::<2>(scale), f32x4_extract_lane::<3>(scale)];
    for l in 0..4 {
        let (m, s) = (f32x4_splat(means[l]), f32x4_splat(scales[l]));
        for i in (0..width).step_by(4) {
            unsafe {
                let at = p.add(l * width + i);
                let v = f32x4_mul(f32x4_mul(f32x4_sub(v128_load(at.cast()), m), s), v128_load(weight.as_ptr().add(i).cast()));
                v128_store(at.cast(), f32x4_add(v, v128_load(bias.as_ptr().add(i).cast())));
            }
        }
    }
}

pub fn normed(x: &[f32], weight: &[f32], bias: &[f32]) -> Vec<f32> {
    let mut y = x.to_vec();
    layer_norm(&mut y, weight, bias);
    y
}

/// The erf form, as PyTorch's F.gelu.
pub fn gelu(x: &mut [f32]) {
    #[cfg(all(target_arch = "wasm32", target_feature = "simd128"))]
    let x = {
        use core::arch::wasm32::*;
        let mut lanes = x.chunks_exact_mut(4);
        for c in &mut lanes {
            unsafe {
                let v = v128_load(c.as_ptr().cast());
                let e = fastmath::erf4(f32x4_mul(v, f32x4_splat(std::f32::consts::FRAC_1_SQRT_2)));
                v128_store(c.as_mut_ptr().cast(), f32x4_mul(f32x4_mul(f32x4_splat(0.5), v), f32x4_add(f32x4_splat(1.0), e)));
            }
        }
        lanes.into_remainder()
    };
    for v in x {
        *v = 0.5 * *v * (1.0 + fastmath::erf(*v * std::f32::consts::FRAC_1_SQRT_2));
    }
}

pub fn silu(x: &mut [f32]) {
    for v in x {
        *v /= 1.0 + fastmath::exp(-*v);
    }
}

/// [rows, 2 · width] -> [rows, width]: the first half times the sigmoid of the second.
pub fn glu(x: &[f32], rows: usize, width: usize) -> Vec<f32> {
    let mut y = vec![0f32; rows * width];
    for (out, row) in y.chunks_exact_mut(width).zip(x.chunks_exact(2 * width)) {
        let (a, b) = row.split_at(width);
        for ((o, a), b) in out.iter_mut().zip(a).zip(b) {
            *o = a / (1.0 + fastmath::exp(-b));
        }
    }
    y
}

pub fn add(x: &mut [f32], y: &[f32]) {
    for (a, b) in x.iter_mut().zip(y) {
        *a += b;
    }
}

pub fn add_scaled(x: &mut [f32], y: &[f32], scale: f32) {
    for (a, b) in x.iter_mut().zip(y) {
        *a += scale * b;
    }
}

/// Eight partial sums, which the compiler turns into SIMD.
#[inline]
pub fn dot(a: &[f32], b: &[f32]) -> f32 {
    let mut acc = [0f32; 8];
    let (ca, cb) = (a.chunks_exact(8), b.chunks_exact(8));
    let (ra, rb) = (ca.remainder(), cb.remainder());
    for (x, y) in ca.zip(cb) {
        for j in 0..8 {
            acc[j] += x[j] * y[j];
        }
    }
    acc.iter().sum::<f32>() + ra.iter().zip(rb).map(|(x, y)| x * y).sum::<f32>()
}

pub fn argmax(row: &[f32]) -> usize {
    let mut best = 0;
    for (i, &v) in row.iter().enumerate() {
        if v > row[best] {
            best = i;
        }
    }
    best
}

/// exp(x) for x <= 0, within about 2 ulp and without branches.
#[inline(always)]
fn exp_negative(x: f32) -> f32 {
    let x = x.max(-87.0);
    let n = (x * std::f32::consts::LOG2_E).round_ties_even();
    let r = x - n * 0.693_145_75 - n * 1.428_606_8e-6;
    let p = 1.0 + r * (1.0 + r * (0.5 + r * (0.166_666_67 + r * (0.041_666_42 + r * (0.008_333_45 + r * 0.001_391_7)))));
    p * f32::from_bits(((n as i32 + 127) as u32) << 23)
}

#[cfg(all(target_arch = "wasm32", target_feature = "simd128"))]
#[inline(always)]
fn exp_negative4(x: core::arch::wasm32::v128) -> core::arch::wasm32::v128 {
    use core::arch::wasm32::*;
    let x = f32x4_max(x, f32x4_splat(-87.0));
    let n = f32x4_nearest(f32x4_mul(x, f32x4_splat(std::f32::consts::LOG2_E)));
    let r = f32x4_sub(f32x4_sub(x, f32x4_mul(n, f32x4_splat(0.693_145_75))), f32x4_mul(n, f32x4_splat(1.428_606_8e-6)));
    let mut p = f32x4_splat(0.001_391_7);
    for c in [0.008_333_45, 0.041_666_42, 0.166_666_67, 0.5, 1.0, 1.0] {
        p = f32x4_add(f32x4_mul(p, r), f32x4_splat(c));
    }
    let scale = i32x4_shl(i32x4_add(i32x4_trunc_sat_f32x4(n), i32x4_splat(127)), 23);
    f32x4_mul(p, scale)
}

/// The row's maximum and Σ exp((row - maximum) · scale); with `store`, the row becomes exp((row - maximum) · scale).
#[cfg(all(target_arch = "wasm32", target_feature = "simd128"))]
fn exp_sum(row: &mut [f32], scale: f32, store: bool) -> (f32, f32) {
    use core::arch::wasm32::*;
    let lanes = row.len() / 4 * 4;
    let p = row.as_mut_ptr();
    unsafe {
        let mut top = f32x4_splat(f32::NEG_INFINITY);
        for i in (0..lanes).step_by(4) {
            top = f32x4_pmax(top, v128_load(p.add(i).cast()));
        }
        let mut most = [0f32; 4];
        v128_store(most.as_mut_ptr().cast(), top);
        let top = row[lanes..].iter().copied().chain(most).fold(f32::NEG_INFINITY, f32::max);
        let (shift, factor) = (f32x4_splat(top), f32x4_splat(scale));
        let mut sum = f32x4_splat(0.0);
        for i in (0..lanes).step_by(4) {
            let e = exp_negative4(f32x4_mul(f32x4_sub(v128_load(p.add(i).cast()), shift), factor));
            if store {
                v128_store(p.add(i).cast(), e);
            }
            sum = f32x4_add(sum, e);
        }
        let mut parts = [0f32; 4];
        v128_store(parts.as_mut_ptr().cast(), sum);
        let mut total: f32 = parts.iter().sum();
        for v in row[lanes..].iter_mut() {
            let e = exp_negative((*v - top) * scale);
            if store {
                *v = e;
            }
            total += e;
        }
        (top, total)
    }
}

#[cfg(not(all(target_arch = "wasm32", target_feature = "simd128")))]
fn exp_sum(row: &mut [f32], scale: f32, store: bool) -> (f32, f32) {
    let top = row.iter().copied().fold(f32::NEG_INFINITY, f32::max);
    let mut total = 0.0;
    for v in row.iter_mut() {
        let e = exp_negative((*v - top) * scale);
        if store {
            *v = e;
        }
        total += e;
    }
    (top, total)
}

/// The softmax of row · scale, in place.
pub fn softmax(row: &mut [f32], scale: f32) {
    let (_, total) = exp_sum(row, scale, true);
    let inverse = 1.0 / total;
    for v in row.iter_mut() {
        *v *= inverse;
    }
}

pub fn log_softmax(row: &mut [f32]) {
    let (top, total) = exp_sum(row, 1.0, false);
    let shift = top + total.ln();
    for v in row.iter_mut() {
        *v -= shift;
    }
}
