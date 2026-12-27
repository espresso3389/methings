//! Branch-free polynomials, so that loops calling them become SIMD.

#[inline(always)]
pub fn exp(x: f32) -> f32 {
    let x = x.clamp(-87.0, 88.0);
    let n = (x * std::f32::consts::LOG2_E).round_ties_even();
    let r = x - n * 0.693_145_75 - n * 1.428_606_8e-6;
    let p = 1.0 + r * (1.0 + r * (0.5 + r * (0.166_666_67 + r * (0.041_666_42 + r * (0.008_333_45 + r * 0.001_391_7)))));
    p * f32::from_bits(((n as i32 + 127) as u32) << 23)
}

/// Abramowitz and Stegun 7.1.26, with an absolute error below 1.5e-7.
#[inline(always)]
pub fn erf(x: f32) -> f32 {
    let a = x.abs();
    let t = 1.0 / (1.0 + 0.327_591_1 * a);
    let y = 1.0 - t * (0.254_829_6 + t * (-0.284_496_74 + t * (1.421_413_7 + t * (-1.453_152_1 + t * 1.061_405_4)))) * exp(-a * a);
    if x < 0.0 { -y } else { y }
}

/// `exp` of four values, with the same operations in the same order.
#[cfg(all(target_arch = "wasm32", target_feature = "simd128"))]
#[inline(always)]
pub fn exp4(x: core::arch::wasm32::v128) -> core::arch::wasm32::v128 {
    use core::arch::wasm32::*;
    let x = f32x4_pmin(f32x4_splat(88.0), f32x4_pmax(f32x4_splat(-87.0), x));
    let n = f32x4_nearest(f32x4_mul(x, f32x4_splat(std::f32::consts::LOG2_E)));
    let r = f32x4_sub(f32x4_sub(x, f32x4_mul(n, f32x4_splat(0.693_145_75))), f32x4_mul(n, f32x4_splat(1.428_606_8e-6)));
    let mut p = f32x4_splat(0.001_391_7);
    for c in [0.008_333_45, 0.041_666_42, 0.166_666_67, 0.5, 1.0, 1.0] {
        p = f32x4_add(f32x4_splat(c), f32x4_mul(r, p));
    }
    f32x4_mul(p, i32x4_shl(i32x4_add(i32x4_trunc_sat_f32x4(n), i32x4_splat(127)), 23))
}

/// `erf` of four values, with the same operations in the same order.
#[cfg(all(target_arch = "wasm32", target_feature = "simd128"))]
#[inline(always)]
pub fn erf4(x: core::arch::wasm32::v128) -> core::arch::wasm32::v128 {
    use core::arch::wasm32::*;
    let a = f32x4_abs(x);
    let t = f32x4_div(f32x4_splat(1.0), f32x4_add(f32x4_splat(1.0), f32x4_mul(f32x4_splat(0.327_591_1), a)));
    let mut p = f32x4_splat(1.061_405_4);
    for c in [-1.453_152_1, 1.421_413_7, -0.284_496_74, 0.254_829_6] {
        p = f32x4_add(f32x4_splat(c), f32x4_mul(t, p));
    }
    let y = f32x4_sub(f32x4_splat(1.0), f32x4_mul(f32x4_mul(t, p), exp4(f32x4_mul(f32x4_neg(a), a))));
    v128_bitselect(f32x4_neg(y), y, f32x4_lt(x, f32x4_splat(0.0)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exp_and_erf_stay_close_to_the_exact_values() {
        let mut worst = [0f64; 2];
        for i in -200_000..200_000 {
            let x = i as f32 * 0.0005;
            if (-80.0..=20.0).contains(&(x * 100.0)) {
                let e = exp(x * 100.0) as f64;
                worst[0] = worst[0].max((e / ((x * 100.0) as f64).exp() - 1.0).abs());
            }
            worst[1] = worst[1].max((erf(x * 6.0) as f64 - erf64(x as f64 * 6.0)).abs());
        }
        assert!(worst[0] < 4e-7, "exp off by {worst:?}");
        assert!(worst[1] < 1e-6, "erf off by {worst:?}");
    }

    fn erf64(x: f64) -> f64 {
        if x.abs() > 6.0 {
            return x.signum();
        }
        let (mut term, mut sum, mut n) = (x, x, 1.0);
        while term.abs() > 1e-17 * sum.abs() {
            term *= 2.0 * x * x / (2.0 * n + 1.0);
            sum += term;
            n += 1.0;
        }
        2.0 / std::f64::consts::PI.sqrt() * (-x * x).exp() * sum
    }
}
