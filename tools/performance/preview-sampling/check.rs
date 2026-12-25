//! Stress the truncated sum against the original scalar/SIMD-dispatched kernel.
use vss_native_core::{noise, random};
#[path = "../src/blended_noise.rs"]
mod kernel;
use kernel::{BlendedNoise, BlendedParameters};
fn main() {
    let mut draws = 0;
    for seed in [0, -917, i64::MAX, i64::MIN] {
        let mut rng = random::Random::new(seed, 0);
        for (scale, smear) in [(0.001, 1.), (0.125, 8.), (1., 4.), (1000., 8.)] {
            let source = BlendedNoise::new(
                &mut rng,
                BlendedParameters {
                    xz_scale: scale,
                    y_scale: scale,
                    xz_factor: 80.,
                    y_factor: 160.,
                    smear_scale_multiplier: smear,
                },
            )
            .unwrap();
            for _ in 0..8192 {
                let p = std::array::from_fn(|_| ((rng.next_double() - 0.5) * 60_000_000.) as i32);
                let actual = source.sample(p[0], p[1], p[2]);
                for goal in [-3., 0., 0.25, 0.5, 1.5, 3.] {
                    let upper = source.raw_upper(p, goal);
                    assert!(
                        actual <= upper && upper <= 3. && actual >= -3.,
                        "{seed}: {p:?}: {actual} vs {upper}"
                    );
                }
                draws += 1;
            }
        }
    }
    println!("{draws} noise draws x 6 cutoffs passed");
}
