//! Evaluate the two independent NormalNoise stacks in parallel. Each axis has
//! lanes [first, second]. For the corner dot products these widen to
//! [first z0, first z1, second z0, second z1]. Only combine the two sums
//! after accumulating every octave in its original order.
use super::{ImprovedNoise, NormalNoise, PAIRS};

impl NormalNoise {
    #[target_feature(enable = "avx2")]
    pub(super) unsafe fn sample_dual(&self, x: f64, y: f64, z: f64) -> f64 {
        use std::arch::x86_64::*;
        const SCALE: f64 = 1.0181268882175227;
        let xx = _mm_set_pd(x * SCALE, x);
        let yy = _mm_set_pd(y * SCALE, y);
        let zz = _mm_set_pd(z * SCALE, z);
        let mut output = _mm_setzero_pd();
        let mut input = self.first.input;
        let mut weight = self.first.value;
        // Both stacks are built with the same amplitude mask and frequencies.
        for ((a, b), &amp) in self
            .first
            .levels
            .iter()
            .zip(&self.second.levels)
            .zip(&self.first.amplitudes)
        {
            if let (Some(a), Some(b)) = (a, b) {
                let axis = |p, k: usize| {
                    let m = _mm_mul_pd(p, _mm_set1_pd(input));
                    let c = _mm_floor_pd(_mm_add_pd(
                        _mm_mul_pd(m, _mm_set1_pd(1. / 33554432.)),
                        _mm_set1_pd(0.5),
                    ));
                    let t = _mm_add_pd(
                        _mm_sub_pd(m, _mm_mul_pd(c, _mm_set1_pd(33554432.))),
                        _mm_set_pd(b.offsets[k], a.offsets[k]),
                    );
                    let i = _mm_floor_pd(t);
                    let v = _mm_cvttpd_epi32(i);
                    let r = _mm_sub_pd(t, _mm_cvtepi32_pd(v));
                    let f = _mm_mul_pd(
                        _mm_mul_pd(_mm_mul_pd(r, r), r),
                        _mm_add_pd(
                            _mm_mul_pd(
                                r,
                                _mm_sub_pd(_mm_mul_pd(r, _mm_set1_pd(6.)), _mm_set1_pd(15.)),
                            ),
                            _mm_set1_pd(10.),
                        ),
                    );
                    (_mm_cvtsi128_si32(v), _mm_extract_epi32::<1>(v), r, f)
                };
                let (ax, bx, x, tx) = axis(xx, 0);
                let (ay, by, y, ty) = axis(yy, 1);
                let (az, bz, z, tz) = axis(zz, 2);
                // 0x50 selects only lanes 0,0,1,1 of the cast, never the undefined upper half.
                let dup = |v| _mm256_permute4x64_pd::<0x50>(_mm256_castpd128_pd256(v));
                let x = dup(x);
                let y = dup(y);
                let z = _mm256_sub_pd(dup(z), _mm256_set_pd(1., 0., 1., 0.));
                let mix = |t, a, b| _mm256_add_pd(a, _mm256_mul_pd(t, _mm256_sub_pd(b, a)));
                let hash = |n: &ImprovedNoise, xx: i32, yy: i32, zz: i32, dx: i32, dy: i32| {
                    let id = (n
                        .p(n.p(xx.wrapping_add(dx)).wrapping_add(yy).wrapping_add(dy))
                        .wrapping_add(zz)
                        & 255) as usize;
                    ((n.p[id] & 15) | (n.p[id + 1] << 4)) as usize
                };
                let point = |dx: i32, dy: i32| {
                    let g = &PAIRS[hash(a, ax, ay, az, dx, dy)];
                    let h = &PAIRS[hash(b, bx, by, bz, dx, dy)];
                    // SAFETY: every entry contains two doubles along each axis.
                    let grad = |k: usize| unsafe {
                        _mm256_insertf128_pd::<1>(
                            _mm256_castpd128_pd256(_mm_loadu_pd(g[k].as_ptr())),
                            _mm_loadu_pd(h[k].as_ptr()),
                        )
                    };
                    let vx = _mm256_sub_pd(x, _mm256_set1_pd(dx as f64));
                    let vy = _mm256_sub_pd(y, _mm256_set1_pd(dy as f64));
                    _mm256_add_pd(
                        _mm256_add_pd(_mm256_mul_pd(grad(0), vx), _mm256_mul_pd(grad(1), vy)),
                        _mm256_mul_pd(grad(2), z),
                    )
                };
                let lo = mix(dup(tx), point(0, 0), point(1, 0));
                let hi = mix(dup(tx), point(0, 1), point(1, 1));
                let v = mix(dup(ty), lo, hi);
                let a = _mm256_castpd256_pd128(v);
                let b = _mm256_extractf128_pd::<1>(v);
                let left = _mm_unpacklo_pd(a, b);
                let right = _mm_unpackhi_pd(a, b);
                let sample = _mm_add_pd(left, _mm_mul_pd(tz, _mm_sub_pd(right, left)));
                output = _mm_add_pd(
                    output,
                    _mm_mul_pd(_mm_mul_pd(_mm_set1_pd(amp), sample), _mm_set1_pd(weight)),
                );
            }
            input *= 2.;
            weight /= 2.;
        }
        (_mm_cvtsd_f64(output) + _mm_cvtsd_f64(_mm_unpackhi_pd(output, output))) * self.factor
    }
}
