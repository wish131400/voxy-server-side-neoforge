//! The End noise permutation is constructed solely from the world seed.
//! Cache exact 8x8 candidate masks, never heights or inferred empty islands.
use super::SimplexNoise;
use std::cell::RefCell;

#[derive(Clone, Copy)]
struct Tile {
    x: i32,
    z: i32,
    bits: u64,
}
const EMPTY: Tile = Tile {
    x: i32::MIN,
    z: i32::MIN,
    bits: 0,
};
thread_local! {
    static TILES: RefCell<(i64,[Tile;256])> = const { RefCell::new((0,[EMPTY;256])) };
}

pub(super) fn sample(seed: i64, noise: &SimplexNoise, x: i32, z: i32) -> f64 {
    TILES.with_borrow_mut(|(previous, tiles)| {
        if *previous != seed {
            tiles.fill(EMPTY);
            *previous = seed;
        }
        let mut value = (100.
            - (x.wrapping_mul(x).wrapping_add(z.wrapping_mul(z)) as f32).sqrt() * 8.)
            .clamp(-100., 80.);
        let (cx, cz) = (x / 2, z / 2);
        for tx in ((cx - 12) >> 3)..=((cx + 12) >> 3) {
            for tz in ((cz - 12) >> 3)..=((cz + 12) >> 3) {
                let tile = &mut tiles[((tx & 15) * 16 + (tz & 15)) as usize];
                if (tile.x, tile.z) != (tx, tz) {
                    let mut bits = 0;
                    for i in 0..64 {
                        let a = i64::from(tx * 8 + (i >> 3));
                        let b = i64::from(tz * 8 + (i & 7));
                        if a * a + b * b > 4096
                            && noise.sample2(a as f64, b as f64) < -0.9f32 as f64
                        {
                            bits |= 1u64 << i;
                        }
                    }
                    *tile = Tile { x: tx, z: tz, bits };
                }
                let mut bits = tile.bits;
                while bits != 0 {
                    let i = bits.trailing_zeros() as i32;
                    bits &= bits - 1;
                    let a = tx * 8 + (i >> 3);
                    let b = tz * 8 + (i & 7);
                    let (dx, dz) = (a - cx, b - cz);
                    if dx.abs() > 12 || dz.abs() > 12 {
                        continue;
                    }
                    let scale = ((a as f32).abs() * 3439. + (b as f32).abs() * 147.) % 13. + 9.;
                    let xx = (x % 2 - dx * 2) as f32;
                    let zz = (z % 2 - dz * 2) as f32;
                    value =
                        value.max((100. - (xx * xx + zz * zz).sqrt() * scale).clamp(-100., 80.));
                }
            }
        }
        (value as f64 - 8.) / 128.
    })
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::density::end_islands;
    use crate::random::Random;

    #[test]
    fn candidate_masks_match_full_search_across_seeds_tiles_and_radius_overflow() {
        for seed in [42, 0, -817, 42] {
            let mut random = Random::new(seed, 0);
            random.consume(17292);
            let noise = SimplexNoise::new(&mut random);
            for (cx, cz) in [
                (0, 0),
                (127, -129),
                (-200, 189),
                (-4567, 3101),
                (46340, -2),
                (3750000, -3750000),
            ] {
                for dx in -9..=9 {
                    for dz in [-16, -1, 0, 1, 15] {
                        let (x, z) = (cx + dx, cz + dz);
                        let actual = sample(seed, &noise, x, z);
                        let expected = end_islands(&noise, x, z);
                        assert!(
                            actual.to_bits() == expected.to_bits()
                                || actual.is_nan() && expected.is_nan(),
                            "{seed} ({x},{z}) {actual} != {expected}"
                        );
                    }
                }
            }
        }
    }
}
