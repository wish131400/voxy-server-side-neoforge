//! Exercise both compiled paths, even on a machine that selects SSE4.1.
use super::*;

#[test]
fn legacy_dispatch_matches_generic_bits_at_boundaries() {
    if !std::arch::is_x86_feature_detected!("sse4.1") {
        return;
    }
    let mut checked = 0;
    for seed in [0, -917, i64::MIN, i64::MAX] {
        let mut random = Random::new(seed, 1);
        let simplex = SimplexNoise::new(&mut random);
        let mut coords = vec![[0.; 3], [-0.; 3]];
        for edge in [-33554432., -16777216., -1., 0., 1., 16777216., 33554432.] {
            for delta in [-1e-7, 0., 1e-7] {
                coords.push([edge + delta, 63.5, -edge - delta]);
                coords.push([17.25, edge + delta, -31.875]);
            }
        }
        for _ in 0..2048 {
            coords.push(std::array::from_fn(|_| {
                (random.next_double() - 0.5) * 60000000.
            }));
        }
        for legacy in [false, true] {
            let noise = NormalNoise::new(&mut random, -4, &[1., 0.25, 0., -0.5], legacy).unwrap();
            for [x, y, z] in coords.iter().copied() {
                let expected = noise.sample_inner(x, y, z).to_bits();
                assert_eq!(unsafe { noise.sample_sse41(x, y, z) }.to_bits(), expected);
                assert_eq!(noise.sample(x, y, z).to_bits(), expected);
                checked += 1;
            }
        }
        for [x, _, z] in coords {
            let expected = simplex.sample2_inner(x, z).to_bits();
            assert_eq!(unsafe { simplex.sample2_sse41(x, z) }.to_bits(), expected);
            assert_eq!(simplex.sample2(x, z).to_bits(), expected);
            checked += 1;
        }
    }
    assert!(checked > 25000);
}

// Independent scalar oracle. Do not use sample_inner here: it also uses the paired kernel.
fn scalar(noise: &ImprovedNoise, xyz: [f64; 3], scale: f64, max: f64) -> f64 {
    let p: [f64; 3] = std::array::from_fn(|k| xyz[k] + noise.offsets[k]);
    let cell = p.map(|v| v.floor() as i32);
    let [x, fy, z]: [f64; 3] = std::array::from_fn(|k| p[k] - cell[k] as f64);
    let lim = if max >= 0. && max < fy { max } else { fy };
    let y = fy
        - if scale == 0. {
            0.
        } else {
            (lim / scale + 1.0e-7_f32 as f64).floor() * scale
        };
    let corners = std::array::from_fn(|i| {
        let [dx, dy, dz] = [(i & 1) as i32, ((i >> 1) & 1) as i32, ((i >> 2) & 1) as i32];
        let a = noise.p(cell[0].wrapping_add(dx));
        let b = noise.p(a.wrapping_add(cell[1]).wrapping_add(dy));
        let hash = noise.p(b.wrapping_add(cell[2]).wrapping_add(dz));
        dot(
            (hash & 15) as usize,
            x - dx as f64,
            y - dy as f64,
            z - dz as f64,
        )
    });
    lerp3(smooth(x), smooth(fy), smooth(z), corners)
}

#[test]
fn paired_corners_match_scalar_at_wrap_and_smear_boundaries() {
    for kind in 0..4 {
        let mut r = Random::new(-917, kind);
        let noise = ImprovedNoise::new(&mut r);
        for i in -256..=256 {
            for delta in [-1e-7, 0., 1e-7] {
                let p = std::array::from_fn(|k| i as f64 - noise.offsets[k] + delta);
                for (s, m) in [(0., 0.), (0.125, -1.), (0.25, 0.125), (684.412, 0.5)] {
                    assert_eq!(
                        noise.sample_scaled(p[0], p[1], p[2], s, m).to_bits(),
                        scalar(&noise, p, s, m).to_bits()
                    );
                }
            }
        }
        for _ in 0..4096 {
            let p = std::array::from_fn(|_| (r.next_double() - 0.5) * 60000000.);
            assert_eq!(
                noise.sample_scaled(p[0], p[1], p[2], 0.25, p[1]).to_bits(),
                scalar(&noise, p, 0.25, p[1]).to_bits()
            );
        }
    }
}

#[cfg(target_arch = "x86_64")]
#[test]
fn paired_octaves_match_independent_stacks_bitwise() {
    if !std::arch::is_x86_feature_detected!("avx2") {
        return;
    }
    let mut checked = 0;
    for seed in [0, -917, i64::MIN, i64::MAX] {
        for kind in 0..4 {
            let mut random = Random::new(seed, kind);
            for (first, amplitudes, legacy) in [
                (0, &[0.][..], false),
                (-1, &[1.][..], true),
                (-4, &[0., -0.5, 0.25, 0., 1.][..], true),
                (-11, &[1., 1., 0., -1., 2., 0., 0.125][..], false),
                (3, &[0.25, 0., 1.][..], false),
                (64, &[1., 1.][..], false),
                (-64, &[1., -1.][..], false),
            ] {
                let noise = NormalNoise::new(&mut random, first, amplitudes, legacy).unwrap();
                let mut check = |[x, y, z]: [f64; 3]| {
                    let expected = noise.sample_inner(x, y, z).to_bits();
                    // SAFETY: the CPU feature is checked above.
                    let got = unsafe { noise.sample_dual(x, y, z) }.to_bits();
                    assert_eq!(
                        got, expected,
                        "seed={seed} kind={kind} first={first} p={x},{y},{z}"
                    );
                    assert_eq!(noise.sample(x, y, z).to_bits(), expected);
                    checked += 1;
                };
                for edge in [
                    -33554432., -16777216., -256., -0., 0., 255., 16777216., 33554432.,
                ] {
                    check([edge, -edge, edge]);
                    for d in [-1e-7, 0., 1e-7] {
                        check([edge + d, 63.5, -edge - d]);
                        check([17.25, edge + d, -31.875]);
                    }
                }
                for _ in 0..1024 {
                    check(std::array::from_fn(|_| {
                        (random.next_double() - 0.5) * 60000000.
                    }));
                }
            }
        }
    }
    assert_eq!(checked, 120960);
}
