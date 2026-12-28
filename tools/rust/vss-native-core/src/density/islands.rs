//! Conservative air test for interpolated island density. Both slide
//! multipliers must be nonnegative so an upper bound survives the graph.
use super::{clamped_lerp, Binary, Graph, Id, Mode, Node, Scratch};
use crate::blended_noise::BlendedNoise;

struct Slide {
    offset: f64,
    start: f64,
    span: f64,
    from: f64,
    to: f64,
}
impl Slide {
    fn parse(g: &Graph, id: Id) -> Option<(Self, Id)> {
        let n = &g.nodes;
        let Node::Binary(Binary::Add, constant, product) = n[id] else {
            return None;
        };
        let Node::Constant(offset) = n[constant] else {
            return None;
        };
        let Node::Binary(Binary::Mul, gradient, sum) = n[product] else {
            return None;
        };
        let Node::Gradient(a, b, from, to) = n[gradient] else {
            return None;
        };
        let Node::Binary(Binary::Add, neg, child) = n[sum] else {
            return None;
        };
        let Node::Constant(other) = n[neg] else {
            return None;
        };
        if a >= b
            || offset != -other
            || offset.abs() > 64.
            || !matches!((from, to), (0., 1.) | (1., 0.))
        {
            return None;
        }
        Some((
            Self {
                offset,
                start: a as f64,
                span: b as f64 - a as f64,
                from,
                to,
            },
            child,
        ))
    }
    fn factor(&self, y: i32) -> f64 {
        clamped_lerp((y as f64 - self.start) / self.span, self.from, self.to)
    }
}

struct Islands<'a> {
    outer: Slide,
    inner: Slide,
    noise: &'a BlendedNoise,
    island: Id,
}
impl<'a> Islands<'a> {
    fn parse(g: &'a Graph, input: Id) -> Option<Self> {
        let (outer, next) = Slide::parse(g, input)?;
        let (inner, sum) = Slide::parse(g, next)?;
        let Node::Binary(Binary::Add, island, blended) = g.nodes[sum] else {
            return None;
        };
        let Node::End(_) = g.nodes[island] else {
            return None;
        };
        let Node::Blended(ref noise) = g.nodes[blended] else {
            return None;
        };
        Some(Self {
            outer,
            inner,
            noise,
            island,
        })
    }

    fn negative(&self, p: [i32; 3], base: f64) -> bool {
        let a = self.outer.factor(p[1]);
        let b = self.inner.factor(p[1]);
        let u = self.outer.offset;
        let v = self.inner.offset;
        // Retain the original grouping. The margin also covers interpolation
        // roundoff between negative corners (both slide offsets <= 64).
        let density = |noise| u + a * (-u + (v + b * (-v + (base + noise))));
        if density(3.) < -1e-10 {
            return true;
        }
        if a == 0. || b == 0. || density(0.1) >= 0. {
            return false;
        }
        // Inversion only controls the cost of tightening the bound.
        // The forward expression alone decides whether to skip this layer.
        let target = -density(0.) / (a * b);
        density(self.noise.raw_upper(p, target)) < -1e-10
    }
}

impl Graph {
    // Intersect the corner proofs before interpolating. A zero bit says
    // nothing about solidity and always requests the original evaluation.
    pub(super) fn island_air_mask(
        &self,
        input: Id,
        x: i32,
        z: i32,
        min: i32,
        height: i32,
        s: &mut Scratch,
    ) -> u64 {
        let (w, h) = (s.width, s.height);
        let cells = height / h;
        if cells > 52 || s.shared_suspended {
            return 0;
        }
        let Some(plan) = Islands::parse(self, input) else {
            return 0;
        };
        self.acquire_corner_lease(s);
        let x0 = x.div_euclid(w) * w;
        let z0 = z.div_euclid(w) * w;
        let mut mask = u64::MAX;
        for dx in 0..=i32::from(x0 != x) {
            for dz in 0..=i32::from(z0 != z) {
                let (xx, zz) = (x0 + dx * w, z0 + dz * w);
                let key = [xx, min, zz];
                if let Some(bits) = s
                    .shared_corner
                    .as_ref()
                    .and_then(|c| c.air_mask(input, h, key))
                {
                    mask &= bits;
                    continue;
                }
                let base = self.compute(plan.island, [xx, min, zz], Mode::Single, s);
                let mut bits = 0u64;
                for i in 0..=cells {
                    if plan.negative([xx, min + i * h, zz], base) {
                        bits |= 1u64 << i;
                    }
                }
                if let Some(c) = s.shared_corner.as_mut() {
                    c.insert_air_mask(input, h, key, bits);
                }
                mask &= bits;
            }
        }
        mask
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::terrain::Terrain;

    #[test]
    fn island_bounds_match_exact_columns_and_reject_unknown_graphs() {
        let mut doc: serde_json::Value =
            serde_json::from_str(include_str!("../../tests/fixtures/worldgen/end.json")).unwrap();
        for seed in [0, 42, -901, i64::MIN] {
            let t = Terrain::from_document(seed, &doc).unwrap();
            let g = &t.graph;
            let id = g.root("final_density").unwrap();
            let Node::Unary(_, m) = g.nodes[id] else {
                panic!()
            };
            let Node::Binary(_, _, interp) = g.nodes[m] else {
                panic!()
            };
            let Node::Marker(_, input) = g.nodes[interp] else {
                panic!()
            };
            let mut rejected = 0;
            for i in 0..160 {
                let (x, z) = match i {
                    0 => (0, 0),
                    1 => (512, 512),
                    2 => (370688, 0),
                    _ => (8 * ((i * 997) % 4093 - 2046), 8 * ((i * 331) % 3907 - 1953)),
                };
                let mut job = t.job(x, z, true).unwrap();
                let s = &mut job.scratch;
                let plan = Islands::parse(g, input).unwrap();
                for y in (0..=128).step_by(4) {
                    if plan.negative(
                        [x, y, z],
                        g.compute(plan.island, [x, 0, z], Mode::Single, s),
                    ) {
                        rejected += 1;
                        assert!(
                            g.compute(input, [x, y, z], Mode::Single, s) < 0.,
                            "{seed} {x} {y} {z}"
                        );
                    }
                }
                let reference = t.base_column(x, z).unwrap();
                let (top, blocks) = t.job(x, z, true).unwrap().interior_base(x, z).unwrap();
                assert_eq!(top, reference.surface_height);
                assert_eq!(blocks, reference.blocks, "{seed} {x} {z}");
            }
            assert!(rejected > 160 * 8);
        }
        let root = &mut doc["settings"]["noise_router"]["final_density"];
        root["argument"]["argument2"]["argument"]["argument"]["argument2"]["argument1"]
            ["to_value"] = serde_json::json!(-1.);
        let t = Terrain::from_document(42, &doc).unwrap();
        let g = &t.graph;
        let Node::Unary(_, m) = g.nodes[g.root("final_density").unwrap()] else {
            panic!()
        };
        let Node::Binary(_, _, interp) = g.nodes[m] else {
            panic!()
        };
        let Node::Marker(_, input) = g.nodes[interp] else {
            panic!()
        };
        let mut job = t.job(0, 0, true).unwrap();
        assert!(Islands::parse(g, input).is_none());
        let reference = t.base_column(0, 0).unwrap();
        assert_eq!(job.interior_base(0, 0).unwrap().1, reference.blocks);
    }
}
