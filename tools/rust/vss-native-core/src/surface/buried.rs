//! Prove when a retained column can keep its unmodified base material.
//! The proof is world-local and depends only on parsed rules, never biome IDs.
use super::{Condition, Rule, StateId};

pub(super) struct Buried {
    min_y: i32,
    max_y: i32,
    // Largest offsets with and without the per-column surface depth.
    limits: [[i32; 2]; 2],
}

impl Buried {
    pub(super) fn compile(rule: &Rule, default: StateId) -> Option<Self> {
        let mut plan = Self {
            min_y: i32::MIN,
            max_y: i32::MAX,
            limits: [[0; 2]; 2],
        };
        plan.visit(rule, default, false).then_some(plan)
    }

    // Every non-default write must be dominated by a false condition.
    // Visit guarded descendants too: only accept predicates that never
    // read preliminary height, secondary depth or temperature.
    fn visit(&mut self, rule: &Rule, default: StateId, guarded: bool) -> bool {
        match rule {
            Rule::Block(id) => guarded || *id == default,
            Rule::Sequence(children) => children.iter().all(|r| self.visit(r, default, guarded)),
            Rule::Condition(test, child) => {
                let mut c = test;
                let mut negated = false;
                while let Condition::Not(inner) = c {
                    c = inner;
                    negated = !negated;
                }
                let excludes = match *c {
                    Condition::Gradient(_, a, b) if a < b => {
                        if negated {
                            self.max_y = self.max_y.min(a);
                        } else {
                            self.min_y = self.min_y.max(b);
                        }
                        true
                    }
                    Condition::Stone(offset, add, 0, ceiling) if !negated => {
                        let Some(n) = offset.checked_add(1) else {
                            return false;
                        };
                        let limit = &mut self.limits[ceiling as usize][add as usize];
                        *limit = (*limit).max(n);
                        true
                    }
                    Condition::Biome(_)
                    | Condition::Noise(..)
                    | Condition::Hole
                    | Condition::Water(..)
                    | Condition::Y(..)
                    | Condition::Steep => false,
                    _ => return false,
                };
                self.visit(child, default, guarded || excludes)
            }
            _ => false,
        }
    }

    pub(super) fn column(&self, depth: i32) -> Option<(i32, i32, i32, i32)> {
        if depth < 0 {
            return None;
        }
        let limit = |[plain, added]: [i32; 2]| Some(plain.max(added.checked_add(depth)?));
        Some((
            self.min_y,
            self.max_y,
            limit(self.limits[0])?,
            limit(self.limits[1])?,
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{blocks::Palette, surface::Surface, terrain::Terrain};

    #[test]
    fn buried_plan_guards_cave_faces_bedrock_and_custom_rules() {
        let mut doc: serde_json::Value =
            serde_json::from_str(include_str!("../../tests/fixtures/worldgen/nether.json"))
                .unwrap();
        doc["block_definitions"] =
            serde_json::from_str(include_str!("../../tests/fixtures/worldgen/blocks.json"))
                .unwrap();
        let mut terrain = Terrain::from_document(42, &doc).unwrap();
        let mut palette = Palette::from_json(&doc["block_definitions"]).unwrap();
        let surface = Surface::new(&mut terrain, &doc, &mut palette).unwrap();
        let plan = surface.buried.as_ref().unwrap();
        assert_eq!(plan.column(3), Some((5, 122, 4, 4)));
        assert!(plan.column(i32::MAX).is_none());
        for test in [
            Condition::Above,
            Condition::Not(Box::new(Condition::Stone(0, true, 0, false))),
            Condition::Stone(0, true, 1, true),
            Condition::Stone(i32::MAX, false, 0, true),
            Condition::Hole,
        ] {
            let rule = Rule::Condition(test, Box::new(Rule::Block(palette.air)));
            assert!(Buried::compile(&rule, surface.default).is_none());
        }
    }
}
