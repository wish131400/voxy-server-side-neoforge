//! Skip only cells whose terrain density is provably non-positive.
//! Each lattice corner gets a one-sided bound on the same density expression.
use super::*;

#[derive(Clone, Copy)]
enum Bound {
    Blended { base: Id, noise: Id },
    // The selected branch is a minimum. Its first operand already
    // bounds the entire branch, even if it adds independent terrain.
    Selected { selector: Id, limit: Id },
    // No finite bound on the other operand. Inspect the actual corner.
    Corner(Id),
}

#[derive(Clone, Copy)]
pub(crate) struct Sky {
    bound: Bound,
    all_corners: bool,
    lo: f64,
    hi: f64,
    from: i32,
    w: i32,
    h: i32,
}
impl Graph {
    fn finite_sky(&self, id: Id) -> bool {
        let (a, b) = self.global_range(id);
        a.is_finite() && b.is_finite() && a.abs().max(b.abs()) < f64::MAX / 16.
    }
    fn classic_sky(&self, root: Id, w: i32, h: i32) -> Option<Sky> {
        let n = &self.nodes;
        let Node::Binary(Binary::Min, a, _) = n[root] else {
            return None;
        };
        let Node::Unary(Unary::Squeeze, mul) = n[a] else {
            return None;
        };
        let Node::Binary(Binary::Mul, k, interp) = n[mul] else {
            return None;
        };
        let Node::Constant(scale) = n[k] else {
            return None;
        };
        if !(0.5..=1.).contains(&scale) {
            return None;
        }
        let Node::Marker(Marker::Interpolated(_), input) = n[interp] else {
            return None;
        };
        let finite = self.finite_sky(input);
        let slide = |id: Id, up: bool| {
            let Node::Binary(Binary::Add, offset, m) = n[id] else {
                return None;
            };
            let Node::Constant(v) = n[offset] else {
                return None;
            };
            let Node::Binary(Binary::Mul, g, sum) = n[m] else {
                return None;
            };
            let Node::Gradient(l, r, a, b) = n[g] else {
                return None;
            };
            let Node::Binary(Binary::Add, neg, child) = n[sum] else {
                return None;
            };
            let Node::Constant(other) = n[neg] else {
                return None;
            };
            if l >= r
                || v != -other
                || v.abs() > 1.
                || if up {
                    a != 0. || b != 1.
                } else {
                    a != 1. || b != 0. || v > -0.01
                }
            {
                return None;
            }
            Some((child, r))
        };
        let (upper, from) = slide(input, true)?;
        let (branch, _) = slide(upper, false)?;
        let Node::Range(slope, lo, hi, yes, _) = n[branch] else {
            return None;
        };
        let Node::Binary(Binary::Min, limit, caves) = n[yes] else {
            return None;
        };
        let bound = match n[slope] {
            Node::Binary(Binary::Add, base, noise)
                if finite && !self.stateful_columns && limit == slope && matches!(n[noise], Node::Blended(_)) =>
                    Bound::Blended { base, noise },
            _ if self.global_range(caves).0 >= -1.0e6 && self.finite_sky(caves) => Bound::Selected { selector: slope, limit },
            _ => Bound::Corner(input),
        };
        Some(Sky {
            bound,
            all_corners: !finite,
            lo,
            hi,
            from,
            w,
            h,
        })
    }
    pub(crate) fn compile_sky(&self, w: i32, h: i32) -> Option<Sky> {
        if w != 4 || !matches!(h, 4 | 8) || self.exposed_column_order {
            return None;
        }
        let root = self.root("final_density").ok()?;
        // The modern volume evaluator has its own stricter geometry.
        // Classic graphs with unbounded inputs must inspect zero-weight
        // corners too, since 0 * infinity can invalidate interpolation.
        self.classic_sky(root, w, h)
    }
}
impl Sky {
    // For the selected range, min(slope, caves) <= slope. Above the
    // lower slide, the upper slide only mixes this with a negative cap.
    // Positive scaling, interpolation and squeeze preserve the sign. Stop
    // as soon as either the range or the negative sign becomes uncertain.
    fn air_layer(self, g: &Graph, s: &mut Scratch, [x, y, z]: [i32; 3], shared: bool) -> bool {
        let w = self.w;
        let x0 = x.div_euclid(w) * w;
        let z0 = z.div_euclid(w) * w;
        // A column on a lattice edge can ignore zero weights. A cached
        // ceiling belongs to every X/Z in the cell and needs all four.
        for dx in 0..=i32::from(shared || x != x0) {
            for dz in 0..=i32::from(shared || z != z0) {
                let p = [x0 + w * dx, y, z0 + w * dz];
                let (base_id, noise) = match self.bound {
                    Bound::Blended { base, noise } => (base, noise),
                    Bound::Selected { selector, limit } => {
                        let value = g.compute(selector, p, Mode::Single, s);
                        if !(self.lo <= value && value < self.hi) { return false; }
                        let upper = if limit == selector { value } else {
                            g.compute(limit, p, Mode::Single, s)
                        };
                        // Lower slide is complete, the upper slide mixes
                        // with a cap <= -0.01. Keep an interpolation margin.
                        if !(-10000.0..-0.002).contains(&upper) { return false; }
                        continue;
                    }
                    Bound::Corner(id) => {
                        let value = if let Some(&v) = s.corners.get(&(id, p)) {
                            v
                        } else {
                            let v = g.compute(id, p, Mode::Single, s);
                            if s.corners.len() < 262144 { s.corners.insert((id, p), v); }
                            v
                        };
                        if !(-10000.0..-0.002).contains(&value) { return false; }
                        continue;
                    }
                };
                let base = g.compute(base_id, p, Mode::Single, s);
                // The validated noise magnitude is below three. Keep a
                // margin at the range boundary as well as at zero.
                const PAD: f64 = 0.002;
                if !(base.abs() < 10000. && base - 3. >= self.lo) {
                    return false;
                }
                let target = self.hi.min(0.) - base - PAD;
                let upper = match &g.nodes[noise] {
                    Node::Blended(n) => n.raw_upper(p, target),
                    _ => return false,
                };
                if !(upper < target) {
                    return false;
                }
            }
        }
        true
    }
    /// Exclusive starting height for the ordinary descending search. The
    /// first uncertain layer is the bottom of the first cell still needed.
    pub(crate) fn ceiling(
        self,
        g: &Graph,
        s: &mut Scratch,
        [x, z]: [i32; 2],
        bottom: i32,
        top: i32,
        shared: bool,
    ) -> i32 {
        let h = self.h;
        // A vertical cache hidden under Flat is pure only inside its
        // owning lattice. The initial-density router may still be ordered.
        if s.span != 16 || s.origin_x != (x & !15)
            || s.origin_z != (z & !15) || s.width != self.w || s.height != h
            || s.beard != 0. || g.exposed_column_order
        {
            return top;
        }
        let shared = shared || self.all_corners;
        // A 16-block chunk has 5x5 lattice columns. Each entry proves every
        // layer from the world top through that Y for ONE corner only. A
        // neighbouring cell may extend this proof but must check its other
        // nonzero-weight corners independently. Raw previews never use it.
        let x0 = x.div_euclid(self.w) * self.w;
        let z0 = z.div_euclid(self.w) * self.w;
        let mut start = bottom;
        for dx in 0..=i32::from(shared || x != x0) {
            for dz in 0..=i32::from(shared || z != z0) {
                let (xx, zz) = (x0 + dx * self.w, z0 + dz * self.w);
                let (a, b) = (xx - s.origin_x, zz - s.origin_z);
                let local = (0..=16).contains(&a) && (0..=16).contains(&b);
                let slot = if local { ((a >> 2) * 5 + (b >> 2)) as usize } else { 0 };
                // A failed proof ends this corner's scan. Revisiting the
                // corner cannot extend it. Keep partial scans local: they
                // may only have stopped at a neighbour's higher ceiling.
                let bit = 1u32 << slot;
                if local && s.sky_finished & bit != 0 {
                    start = start.max(s.sky_corners[slot]);
                    if start >= top { return top; }
                    continue;
                }
                let key = if local && s.span == 16 && (s.origin_x | s.origin_z) & 15 == 0 {
                    sky_cache::SkyCache::key(xx, zz, a == 16, b == 16)
                } else { None };
                if local && s.sky_corners[slot] == i32::MAX {
                    if let Some(proof) = key.and_then(|k| g.sky_cache.get(k)) {
                        s.sky_corners[slot] = proof;
                        s.sky_finished |= bit;
                        start = start.max(proof);
                        if start >= top { return top; }
                        continue;
                    }
                }
                let mut y = if local && s.sky_corners[slot] != i32::MAX {
                    s.sky_corners[slot] - h
                } else { top };
                while y >= self.from && y >= start {
                    if !self.air_layer(g, s, [xx, y, zz], false) {
                        if local {
                            let proof = (y + h).min(top);
                            s.sky_corners[slot] = proof;
                            s.sky_finished |= bit;
                            if let Some(k) = key { g.sky_cache.put(k, proof); }
                        }
                        break;
                    }
                    y -= h;
                }
                if local && y < top {
                    s.sky_corners[slot] = y + h;
                }
                start = start.max(y + h);
                if start >= top { return top; }
            }
        }
        start
    }
}
