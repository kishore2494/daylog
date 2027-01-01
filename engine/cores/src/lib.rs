//! The fast steps of Daylog's own two small engines, for the browser (WebAssembly with SIMD):
//! `web/words.js` (search by meaning) uses `m2` and `m4`, `web/photo-eye.js` (photo to calories) uses all of it (feature `eye`).
//! The pages lay out the memory themselves, from address 65536 up, and check before the first use that the whole numbers are exact on this
//! processor. Nothing here keeps a state, and nothing is imported. Built twice: with and without relaxed SIMD (`build.sh`).
#![no_std]
#![allow(clippy::missing_safety_doc, clippy::too_many_arguments)]
use core::arch::wasm32::*;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    unreachable()
}

#[inline(always)]
unsafe fn load(at: usize) -> v128 {
    unsafe { v128_load(at as *const v128) }
}
#[inline(always)]
unsafe fn store(at: usize, v: v128) {
    unsafe { v128_store(at as *mut v128, v) }
}

/// a + the sums of four products each of whole numbers from -127 to 127
#[cfg(not(target_feature = "relaxed-simd"))]
#[inline(always)]
fn dot(a: v128, p: v128, q: v128) -> v128 {
    i32x4_add(a, i32x4_extadd_pairwise_i16x8(i16x8_add(i16x8_extmul_low_i8x16(p, q), i16x8_extmul_high_i8x16(p, q))))
}
/// the same in one step, where the processor has one; it may be inexact on some, which is why the pages check it first
#[cfg(target_feature = "relaxed-simd")]
#[inline(always)]
fn dot(a: v128, p: v128, q: v128) -> v128 {
    i32x4_relaxed_dot_i8x16_i7x16_add(p, q, a)
}

/// The heavy step: y = x · Wᵀ for `M` rows of x by 4 rows of W at a time. x: n rows of d, w: o rows of d, y: n rows of o sums.
#[inline(always)]
unsafe fn rows<const M: usize>(x0: usize, d: usize, w: usize, o: usize, y: usize) {
    unsafe {
        let mut a = [[i32x4_splat(0); 4]; M];
        let mut k = 0;
        while k < d {
            let mut p = [i32x4_splat(0); M];
            for (t, p) in p.iter_mut().enumerate() {
                *p = load(x0 + t * d + k);
            }
            for c in 0..4 {
                let q = load(w + c * d + k);
                for t in 0..M {
                    a[t][c] = dot(a[t][c], p[t], q);
                }
            }
            k += 16;
        }
        for (t, a) in a.iter().enumerate() {
            let s = i32x4_add(i32x4_shuffle::<0, 4, 1, 5>(a[0], a[1]), i32x4_shuffle::<2, 6, 3, 7>(a[0], a[1]));
            let u = i32x4_add(i32x4_shuffle::<0, 4, 1, 5>(a[2], a[3]), i32x4_shuffle::<2, 6, 3, 7>(a[2], a[3]));
            store(y + t * o * 4, i32x4_add(i32x4_shuffle::<0, 1, 4, 5>(s, u), i32x4_shuffle::<2, 3, 6, 7>(s, u)));
        }
    }
}
#[inline(always)]
unsafe fn product<const M: usize>(x: usize, n: usize, d: usize, w: usize, o: usize, y: usize) {
    unsafe {
        let mut j = 0;
        while j < o {
            let (wj, yj) = (w + j * d, y + j * 4);
            let mut i = 0;
            while i + M <= n {
                rows::<M>(x + i * d, d, wj, o, yj + i * o * 4);
                i += M;
            }
            while i < n {
                rows::<1>(x + i * d, d, wj, o, yj + i * o * 4);
                i += 1;
            }
            j += 4;
        }
    }
}
/// two rows at a time: quickest on most phones
#[unsafe(no_mangle)]
pub unsafe extern "C" fn m2(x: usize, n: usize, d: usize, w: usize, o: usize, y: usize) {
    unsafe { product::<2>(x, n, d, w, o, y) }
}
/// four rows at a time: quickest on most computers
#[unsafe(no_mangle)]
pub unsafe extern "C" fn m4(x: usize, n: usize, d: usize, w: usize, o: usize, y: usize) {
    unsafe { product::<4>(x, n, d, w, o, y) }
}

#[cfg(feature = "eye")]
mod eye {
    use super::{load, store};
    use core::arch::wasm32::*;

    #[inline(always)]
    fn sum(s: v128) -> f32 {
        f32x4_extract_lane::<0>(s) + f32x4_extract_lane::<1>(s) + f32x4_extract_lane::<2>(s) + f32x4_extract_lane::<3>(s)
    }
    #[inline(always)]
    fn greater(a: f32, b: f32) -> f32 {
        if a > b { a } else { b }
    }
    #[inline(always)]
    unsafe fn number(at: usize) -> f32 {
        unsafe { (at as *const f32).read() }
    }
    #[inline(always)]
    unsafe fn keep(at: usize, v: f32) {
        unsafe { (at as *mut f32).write(v) }
    }

    /// a row of n weights: 4 bits each in the file, a byte of scale for every blk of them -> whole numbers from -127 to 127, one scale a row
    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn row(src: usize, u: usize, n: usize, blk: usize, dst: usize) -> f32 {
        unsafe {
            let (half, blocks) = (blk / 2, n / blk);
            let scale = |b: usize| i32::from(((u + b) as *const u8).read());
            let mut top = 1;
            for b in 0..blocks {
                let mut most = 0;
                for k in 0..half {
                    let v = i32::from(((src + b * half + k) as *const i8).read());
                    most = most.max(((v << 28) >> 28).abs()).max((v >> 4).abs());
                }
                top = top.max(most * scale(b));
            }
            for b in 0..blocks {
                let f = scale(b) as f32 * 127.0 / top as f32;
                let mut table = [0i8; 16];
                for c in -8i32..8 {
                    table[(c & 15) as usize] = f32x4_extract_lane::<0>(f32x4_nearest(f32x4_splat(c.max(-7) as f32 * f))) as i8;
                }
                let (t, low) = (v128_load(table.as_ptr().cast()), i8x16_splat(15));
                let (s, to) = (src + b * half, dst + b * blk);
                let mut k = 0;
                while k < half {
                    let v = load(s + k);
                    let (lo, hi) = (i8x16_swizzle(t, v128_and(v, low)), i8x16_swizzle(t, u8x16_shr(v, 4)));
                    store(to + 2 * k, i8x16_shuffle::<0, 16, 1, 17, 2, 18, 3, 19, 4, 20, 5, 21, 6, 22, 7, 23>(lo, hi));
                    store(to + 2 * k + 16, i8x16_shuffle::<8, 24, 9, 25, 10, 26, 11, 27, 12, 28, 13, 29, 14, 30, 15, 31>(lo, hi));
                    k += 16;
                }
            }
            top as f32 / 127.0
        }
    }

    /// n rows of d numbers -> whole numbers, with a scale for each row
    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn q8(x: usize, n: usize, d: usize, y: usize, sc: usize) {
        unsafe {
            for i in 0..n {
                let (a, b) = (x + i * d * 4, y + i * d);
                let mut m = f32x4_splat(1e-9);
                let mut k = 0;
                while k < d * 4 {
                    m = f32x4_max(m, f32x4_abs(load(a + k)));
                    k += 16;
                }
                let t = greater(greater(f32x4_extract_lane::<0>(m), f32x4_extract_lane::<1>(m)), greater(f32x4_extract_lane::<2>(m), f32x4_extract_lane::<3>(m)));
                keep(sc + i * 4, t / 127.0);
                let q = f32x4_splat(127.0 / t);
                let whole = |at: usize| i32x4_trunc_sat_f32x4(f32x4_nearest(f32x4_mul(load(at), q)));
                let mut k = 0;
                while k < d {
                    let p = a + k * 4;
                    store(b + k, i8x16_narrow_i16x8(i16x8_narrow_i32x4(whole(p), whole(p + 16)), i16x8_narrow_i32x4(whole(p + 32), whole(p + 48))));
                    k += 16;
                }
            }
        }
    }

    /// the sums back to numbers: times the scale of the row and of the column, plus the constant
    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn dq(y: usize, n: usize, o: usize, sx: usize, sw: usize, bi: usize) {
        unsafe {
            for i in 0..n {
                let (a, q) = (y + i * o * 4, f32x4_splat(number(sx + i * 4)));
                let mut k = 0;
                while k < o * 4 {
                    store(a + k, f32x4_add(f32x4_mul(f32x4_mul(f32x4_convert_i32x4(load(a + k)), q), load(sw + k)), load(bi + k)));
                    k += 16;
                }
            }
        }
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn norm(x: usize, y: usize, n: usize, d: usize, g: usize, b: usize, eps: f32) {
        unsafe {
            for i in 0..n {
                let (a, c, e) = (x + i * d * 4, y + i * d * 4, d * 4);
                let mut s = f32x4_splat(0.0);
                let mut k = 0;
                while k < e {
                    s = f32x4_add(s, load(a + k));
                    k += 16;
                }
                let mean = f32x4_splat(sum(s) / d as f32);
                s = f32x4_splat(0.0);
                k = 0;
                while k < e {
                    let v = f32x4_sub(load(a + k), mean);
                    s = f32x4_add(s, f32x4_mul(v, v));
                    k += 16;
                }
                let r = f32x4_splat(1.0 / f32x4_extract_lane::<0>(f32x4_sqrt(f32x4_splat(sum(s) / d as f32 + eps))));
                k = 0;
                while k < e {
                    store(c + k, f32x4_add(f32x4_mul(f32x4_mul(f32x4_sub(load(a + k), mean), r), load(g + k)), load(b + k)));
                    k += 16;
                }
            }
        }
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn add(x: usize, y: usize, n: usize) {
        unsafe {
            let mut k = 0;
            while k < n * 4 {
                store(x + k, f32x4_add(load(x + k), load(y + k)));
                k += 16;
            }
        }
    }

    /// one head: how much place i looks at place j. q, k, v lie w numbers apart; t is room for one row, the caller makes the row add up to 1
    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn look(q: usize, k: usize, n: usize, w: usize, d: usize, f: f32, t: usize) -> f32 {
        unsafe {
            let mut top = -1e9f32;
            for j in 0..n {
                let b = k + j * w * 4;
                let mut s = f32x4_splat(0.0);
                let mut c = 0;
                while c < d * 4 {
                    s = f32x4_add(s, f32x4_mul(load(q + c), load(b + c)));
                    c += 16;
                }
                let z = sum(s) * f;
                top = greater(z, top);
                keep(t + j * 4, z);
            }
            top
        }
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "C" fn mix(t: usize, v: usize, n: usize, w: usize, d: usize, o: usize) {
        unsafe {
            let mut c = 0;
            while c < d * 4 {
                store(o + c, f32x4_splat(0.0));
                c += 16;
            }
            for j in 0..n {
                let (p, b) = (f32x4_splat(number(t + j * 4)), v + j * w * 4);
                let mut c = 0;
                while c < d * 4 {
                    store(o + c, f32x4_add(load(o + c), f32x4_mul(p, load(b + c))));
                    c += 16;
                }
            }
        }
    }
}
