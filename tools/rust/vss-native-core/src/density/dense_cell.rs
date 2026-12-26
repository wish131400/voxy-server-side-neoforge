//! Exact 4 x 8 x 4 density evaluation. Only batch the arithmetic above the
//! interpolators: corner queries still use the graph's own Single evaluator.
use super::{
    java_max, java_min, lerp, unary, Binary, Graph, Id, Marker, Mode, Node, Scratch, Spline,
};

pub(crate) type Cell = [f64; 128];

impl Graph {
    // min(squeeze(k * range(q, min(q, caves), ...)), cap) is negative
    // throughout the cell if every lane selects the bounded branch. Only
    // called after dense_workspace has validated the entire expression.
    pub(crate) fn negative_selector(&self, id: Id, base: [i32; 3], s: &mut Scratch, stack: &mut [Cell]) -> bool {
        if self.has_stateful_queries() { return false; }
        let Node::Binary(Binary::Min, a, cap) = self.nodes[id] else { return false };
        let Node::Unary(super::Unary::Squeeze, b) = self.nodes[a] else { return false };
        let Node::Binary(Binary::Mul, k, r) = self.nodes[b] else { return false };
        let Node::Constant(scale) = self.nodes[k] else { return false };
        let Node::Range(q, lo, hi, yes, _) = self.nodes[r] else { return false };
        let Node::Binary(Binary::Min, limit, caves) = self.nodes[yes] else { return false };
        let bounded = |n| {
            let (l, h) = self.global_range(n);
            l.is_finite() && h.is_finite()
        };
        q == limit && (0.5..=1.).contains(&scale) && lo.is_finite() && hi.is_finite()
            && bounded(cap) && bounded(caves)
            && self.dense_cell(q, base, s, stack).is_some()
            && stack[0].iter().all(|&v| v.is_finite() && v >= lo && v < hi && v < -1e-12)
    }

    /// Limit expansion even for deep or highly shared user-defined graphs.
    /// No per-block caches, shifts or unknown functions in the batched region.
    pub(crate) fn dense_workspace(&self, id: Id, x: i32, z: i32, s: &Scratch) -> Option<Vec<Cell>> {
        if self.exposed_column_order
            || self.initial_column_order
            || !s.use_column_plan
            || (s.width, s.height, s.span, s.origin_x, s.origin_z) != (4, 8, 16, x, z)
            || x % 16 != 0
            || z % 16 != 0
            || s.prepared_cell.is_some()
            || s.counter != 0
            || s.column_edges.iter().any(Option::is_some)
        {
            return None;
        }
        fn depth(g: &Graph, id: Id, left: &mut u8, y_only: bool) -> Option<usize> {
            *left = left.checked_sub(1)?;
            let child = |n, left: &mut u8| depth(g, n, left, y_only);
            Some(match &g.nodes[id] {
                Node::Marker(Marker::Interpolated(_), _) if !y_only => 1,
                Node::Marker(Marker::Cache2d, _)
                    if !y_only && !g.stateful_columns && !g.column_plan.y_dependent[id] => 1,
                Node::Constant(_) | Node::Gradient(..) | Node::Axis(1) => 1,
                Node::Unary(_, n) | Node::Clamp(n, ..) => child(*n, left)?,
                Node::Binary(_, a, b) => child(*a, left)?.max(1 + child(*b, left)?),
                Node::Range(n, _, _, a, b) => child(*n, left)?
                    .max(1 + child(*a, left)?)
                    .max(2 + child(*b, left)?),
                Node::Spline(Spline::Multipoint { coordinate, .. }) if !y_only => {
                    depth(g, *coordinate, left, true)?;
                    1
                }
                _ => return None,
            })
        }
        let mut budget = 64;
        let slots = depth(self, id, &mut budget, false)?;
        Some(vec![[0.; 128]; slots])
    }

    /// Return None rather than speculatively evaluating nested splines or
    /// reusing an incomplete corner cache. The caller replays the whole cell.
    pub(crate) fn dense_cell(
        &self,
        id: Id,
        base: [i32; 3],
        s: &mut Scratch,
        stack: &mut [Cell],
    ) -> Option<()> {
        match self.nodes[id] {
            Node::Constant(c) => stack[0].fill(c),
            Node::Spline(Spline::Multipoint {
                coordinate,
                ref points,
            }) => {
                // The binary search selects the first/last knot outside the
                // full knot range. Only constant knots can broadcast a row.
                let ordered = points.windows(2).all(|w| w[0].0 <= w[1].0);
                for (i, row) in stack[0].chunks_exact_mut(16).enumerate() {
                    let y = base[1] + i as i32;
                    let p = [base[0], y, base[2]];
                    let f = self.compute(coordinate, p, Mode::Cell, s) as f32;
                    let edge = if f < points[0].0 {
                        Some(&points[0])
                    } else if f >= points.last().unwrap().0 {
                        points.last()
                    } else {
                        None
                    };
                    if ordered && matches!(edge, Some((_, Spline::Constant(_), _))) {
                        row.fill(self.compute(id, p, Mode::Cell, s));
                    } else {
                        return None;
                    }
                }
            }
            Node::Gradient(..) | Node::Axis(1) => {
                for (i, row) in stack[0].chunks_exact_mut(16).enumerate() {
                    row.fill(self.compute(
                        id,
                        [base[0], base[1] + i as i32, base[2]],
                        Mode::Cell,
                        s,
                    ));
                }
            }
            Node::Marker(Marker::Cache2d, _) => {
                // Only proven Y-independent expressions pass dense_workspace.
                for x in 0..4 {
                    for z in 0..4 {
                        stack[0][(x * 4 + z) as usize] =
                            self.compute(id, [base[0] + x, base[1], base[2] + z], Mode::Cell, s);
                    }
                }
                for row in 1..8 {
                    stack[0].copy_within(..16, row * 16);
                }
            }
            Node::Marker(Marker::Interpolated(slot), _) => {
                // A non-edge query always resolves the complete eight corners.
                self.compute(id, [base[0] + 1, base[1], base[2]], Mode::Cell, s);
                let (_, v) = s.cells[slot].filter(|(origin, _)| *origin == base)?;
                for x in 0..4 {
                    let fx = x as f64 / 4.;
                    let a = lerp(fx, v[0], v[1]);
                    let b = lerp(fx, v[2], v[3]);
                    let c = lerp(fx, v[4], v[5]);
                    let d = lerp(fx, v[6], v[7]);
                    for y in 0..8 {
                        let fy = y as f64 / 8.;
                        let lo = lerp(fy, a, b);
                        let hi = lerp(fy, c, d);
                        for z in 0..4 {
                            stack[0][y * 16 + x * 4 + z] = lerp(z as f64 / 4., lo, hi);
                        }
                    }
                }
            }
            Node::Unary(op, n) => {
                self.dense_cell(n, base, s, stack)?;
                for v in &mut stack[0] {
                    *v = unary(op, *v);
                }
            }
            Node::Clamp(n, a, b) => {
                self.dense_cell(n, base, s, stack)?;
                for v in &mut stack[0] {
                    *v = v.clamp(a, b);
                }
            }
            Node::Range(n, lo, hi, yes, no) => {
                self.dense_cell(n, base, s, stack)?;
                let inside = |v: f64| v >= lo && v < hi;
                let first = inside(stack[0][0]);
                if stack[0].iter().all(|&v| inside(v) == first) {
                    self.dense_cell(if first { yes } else { no }, base, s, stack)?;
                } else {
                    self.dense_cell(yes, base, s, &mut stack[1..])?;
                    self.dense_cell(no, base, s, &mut stack[2..])?;
                    for i in 0..128 {
                        stack[0][i] = if inside(stack[0][i]) {
                            stack[1][i]
                        } else {
                            stack[2][i]
                        };
                    }
                }
            }
            Node::Binary(op, a, b) => {
                self.dense_cell(a, base, s, stack)?;
                let (lo, hi) = if self.stateful_columns {
                    (f64::NEG_INFINITY, f64::INFINITY)
                } else {
                    self.column_plan.bounds[b]
                };
                // Do not resolve the RHS if no lane requests it. The scalar
                // multiply maps either signed zero to positive zero.
                match op {
                    Binary::Mul if stack[0].iter().all(|&v| v == 0.) => {
                        stack[0].fill(0.);
                        return Some(());
                    }
                    Binary::Min if stack[0].iter().all(|&v| v < lo) => return Some(()),
                    Binary::Max if stack[0].iter().all(|&v| v > hi) => return Some(()),
                    _ => {}
                }
                self.dense_cell(b, base, s, &mut stack[1..])?;
                let (l, r) = stack.split_at_mut(1);
                for (v, &w) in l[0].iter_mut().zip(&r[0]) {
                    *v = match op {
                        Binary::Add => *v + w,
                        Binary::Mul => {
                            if *v == 0. {
                                0.
                            } else {
                                *v * w
                            }
                        }
                        Binary::Min => {
                            if *v < lo {
                                *v
                            } else {
                                java_min(*v, w)
                            }
                        }
                        Binary::Max => {
                            if *v > hi {
                                *v
                            } else {
                                java_max(*v, w)
                            }
                        }
                    };
                }
            }
            _ => unreachable!("validated cell expression"),
        }
        Some(())
    }
}
