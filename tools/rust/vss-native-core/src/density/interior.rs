//! Full vertical sampling for a single interpolator with a pure input graph.
use super::{lerp, unary, Binary, Graph, Id, Marker, Mode, Node, Scratch, Unary};

impl Graph {
    // Prove that zero-weight corners cannot introduce infinities or NaNs.
    // In particular End's Java i32 radius can wrap before the square root.
    fn corner_bound(&self, id: Id, budget: &mut u8, safe_radius: bool) -> Option<f64> {
        *budget = budget.checked_sub(1)?;
        let bound = match self.nodes[id] {
            Node::Constant(c) => c.abs(),
            Node::Gradient(a, b, c, d) if a < b => 2. * (c.abs() + d.abs()),
            Node::Blended(_) => 16.,
            Node::End(_) if safe_radius => 1.,
            Node::Binary(op @ (Binary::Add | Binary::Mul), a, b) => {
                let x = self.corner_bound(a, budget, safe_radius)?;
                let z = self.corner_bound(b, budget, safe_radius)?;
                if matches!(op, Binary::Mul) {
                    x * z
                } else {
                    x + z
                }
            }
            _ => return None,
        };
        (bound < 1e100).then_some(bound)
    }

    pub(crate) fn interior_density(
        &self,
        id: Id,
        x: i32,
        z: i32,
        min: i32,
        height: i32,
        s: &mut Scratch,
        mut write: impl FnMut(i32, bool),
    ) -> bool {
        if self.stateful_columns || self.exposed_column_order || !s.use_column_plan {
            return false;
        }
        let Node::Unary(Unary::Squeeze, mul) = self.nodes[id] else {
            return false;
        };
        let Node::Binary(Binary::Mul, k, interp) = self.nodes[mul] else {
            return false;
        };
        let Node::Constant(scale) = self.nodes[k] else {
            return false;
        };
        let Node::Marker(Marker::Interpolated(_), input) = self.nodes[interp] else {
            return false;
        };
        let (w, h) = (s.width, s.height);
        let x0 = x.div_euclid(w) * w;
        let z0 = z.div_euclid(w) * w;
        let radius = |v: i32| i64::from((v / 8).abs().max(((v + w) / 8).abs()));
        let safe = radius(x0).pow(2) + radius(z0).pow(2) <= i32::MAX as i64;
        if scale == 0. || self.corner_bound(input, &mut 64, safe).is_none() {
            return false;
        }
        let fx = (x - x0) as f64 / w as f64;
        let fz = (z - z0) as f64 / w as f64;
        // Resolve the X pair once per corner layer. Keep Cell mode's X,Y,Z
        // arithmetic, including squeeze and the original fluid test at every Y.
        let layer = |y, s: &mut Scratch| {
            let mut row = |zz| {
                let a = self.compute(input, [x0, y, zz], Mode::Single, s);
                if x == x0 {
                    a
                } else {
                    lerp(fx, a, self.compute(input, [x0 + w, y, zz], Mode::Single, s))
                }
            };
            let a = row(z0);
            [a, if z == z0 { a } else { row(z0 + w) }]
        };
        let air = if scale > 0. {
            self.island_air_mask(input, x, z, min, height, s)
        } else {
            0
        };
        let mut previous = None;
        for (i, bottom) in (min..min + height).step_by(h as usize).enumerate().rev() {
            if air != 0 && (air >> i) & 3 == 3 {
                previous = None;
                for dy in (0..h).rev() {
                    s.advance_block();
                    write(bottom + dy, false);
                }
                continue;
            }
            // A transition still needs both original endpoint values.
            let upper = previous.unwrap_or_else(|| layer(bottom + h, s));
            let lower = layer(bottom, s);
            for dy in (0..h).rev() {
                s.advance_block();
                let fy = dy as f64 / h as f64;
                let v = lerp(
                    fz,
                    lerp(fy, lower[0], upper[0]),
                    lerp(fy, lower[1], upper[1]),
                );
                write(bottom + dy, unary(Unary::Squeeze, scale * v) > 0.);
            }
            previous = Some(lower);
        }
        true
    }
}
#[cfg(test)]
mod tests {
    use crate::terrain::Terrain;

    #[test]
    fn full_interior_matches_scalar_on_lattice_between_corners_and_beyond_safe_radius() {
        for text in [
            include_str!("../../tests/fixtures/worldgen/nether.json"),
            include_str!("../../tests/fixtures/worldgen/end.json"),
        ] {
            let doc = serde_json::from_str(text).unwrap();
            for seed in [42, -43219] {
                let t = Terrain::from_document(seed, &doc).unwrap();
                for (cx, cz) in [
                    (0, 0),
                    (512, 512),
                    (-4588, -1531),
                    (1605, -1456),
                    (380000, -9),
                ] {
                    for dx in -4..=4 {
                        for dz in [-4, -1, 0, 3] {
                            let (x, z) = (cx + dx, cz + dz);
                            let reference = t.base_column(x, z).unwrap();
                            let mut job = t.job(x, z, true).unwrap();
                            let (top, blocks) = job.interior_base(x, z).unwrap();
                            assert_eq!(top, reference.surface_height);
                            assert_eq!(blocks, reference.blocks, "{seed} {x} {z}");
                        }
                    }
                }
                let mut job = t.job(0, 0, true).unwrap();
                assert!(t.graph.interior_density(
                    t.graph.root("final_density").unwrap(),
                    0,
                    0,
                    t.min_y,
                    t.height,
                    &mut job.scratch,
                    |_, _| {}
                ));
            }
        }
    }
}
