//! Sign-only rejection for the Raw preview scan. Never memoize bounds as samples.
use super::{Binary, Graph, Id, Mode, Node, Scratch, Unary};

impl Graph {
    // A finite cap bounds positive outcomes; NaN in the additive correction
    // propagates to the root and is never positive. Do not commute min.
    fn correction_ceiling(&self, id: Id, depth: u8) -> Option<f64> {
        if depth > 6 {
            return None;
        }
        let cap = |n| self.correction_ceiling(n, depth + 1);
        let u = match self.nodes[id] {
            Node::Constant(c) => c,
            Node::Marker(_, child) => cap(child)?,
            Node::Binary(Binary::Min, a, _) => {
                // Only the left constant: java_min(NaN, rhs) can select rhs.
                let Node::Constant(c) = self.nodes[a] else {
                    return None;
                };
                c
            }
            Node::Binary(Binary::Add, a, b) => cap(a)? + cap(b)?,
            Node::Binary(Binary::Mul, a, b) => {
                let Node::Constant(c) = self.nodes[a] else {
                    return None;
                };
                if c <= 0. {
                    return None;
                }
                c * cap(b)?
            }
            _ => return None,
        };
        u.is_finite().then_some(u)
    }

    /// A cap on an additive correction can reject air even when the main
    /// minimum is not the root. Derive it once per column, not at each Y.
    pub(crate) fn preview_correction(&self, id: Id) -> Option<(Id, f64)> {
        if self.exposed_column_order {
            return None;
        }
        let Node::Binary(Binary::Add, a, b) = self.nodes[id] else {
            return None;
        };
        for (main, extra) in [(a, b), (b, a)] {
            if let Node::Binary(Binary::Min, first, _) = self.nodes[main] {
                if let Some(u) = self.correction_ceiling(extra, 0) {
                    return Some((first, u));
                }
            }
        }
        None
    }

    pub(crate) fn raw_positive(
        &self,
        id: Id,
        p: [i32; 3],
        s: &mut Scratch,
        correction: Option<(Id, f64)>,
    ) -> bool {
        if let Some((first, cap)) = correction {
            let v = self.compute(first, p, Mode::Raw, s);
            if v.is_finite() && v + cap < -1e-10 {
                return false;
            }
            return self.compute(id, p, Mode::Raw, s) > 0.;
        }
        // Unknown graphs and order-sensitive queries keep the full evaluator.
        // In particular, java_min(NaN, b) can return b, not NaN.
        if !self.exposed_column_order {
            if let Node::Binary(Binary::Min, a, _) = self.nodes[id] {
                if self
                    .preview_upper(a, p, s, 0)
                    .is_some_and(|u| u.is_finite() && u < -1e-10)
                {
                    return false;
                }
                // Even when the bound is inconclusive a nonpositive first
                // operand rules out a positive minimum. NaN falls through.
                if self.compute(a, p, Mode::Raw, s) <= 0. {
                    return false;
                }
            }
        }
        self.compute(id, p, Mode::Raw, s) > 0.
    }

    // A nested min with an unbounded RHS may introduce NaN, invalidating
    // subsequent monotone transforms. Require the existing finite certificate.
    fn preview_finite(&self, id: Id) -> bool {
        self.column_plan
            .bounds
            .get(id)
            .is_some_and(|(l, h)| l.is_finite() && h.is_finite())
    }

    pub(super) fn preview_upper(
        &self,
        id: Id,
        p: [i32; 3],
        s: &mut Scratch,
        depth: u8,
    ) -> Option<f64> {
        if depth > 22 {
            return None;
        }
        let next = |n, s: &mut Scratch| self.preview_upper(n, p, s, depth + 1);
        let upper = match self.nodes[id] {
            Node::Marker(_, a) => next(a, s),
            Node::Binary(Binary::Min, a, b) if self.preview_finite(b) => next(a, s),
            Node::Unary(Unary::Squeeze, a) => Some(super::unary(Unary::Squeeze, next(a, s)?)),
            Node::Binary(op @ (Binary::Add | Binary::Mul), a, b)
                if matches!(self.nodes[a], Node::Constant(_) | Node::Gradient(..)) =>
            {
                let f = self.compute(a, p, Mode::Raw, s);
                if !f.is_finite() {
                    return None;
                }
                match op {
                    Binary::Add => Some(f + next(b, s)?),
                    _ if f == 0. => Some(0.),
                    _ if f > 0. => Some(f * next(b, s)?),
                    _ => None,
                }
            }
            Node::Range(n, lo, hi, yes, _) => {
                let Node::Binary(Binary::Min, a, b) = self.nodes[yes] else {
                    return None;
                };
                if a != n || !self.preview_finite(b) {
                    return None;
                }
                let Node::Binary(Binary::Add, base, noise) = self.nodes[n] else {
                    return None;
                };
                let Node::Blended(ref kernel) = self.nodes[noise] else {
                    return None;
                };
                let v = self.compute(base, p, Mode::Raw, s);
                // The validated kernel parameters imply abs(noise) < 3. The 0.3 cutoff only changes when we try the bound.
                if !v.is_finite() || v > 0.3 || v - 3. < lo {
                    return None;
                }
                let upper = v + kernel.raw_upper(p, -v - 1e-8);
                (upper < hi).then_some(upper)
            }
            _ => None,
        }?;
        upper.is_finite().then_some(upper)
    }
}
