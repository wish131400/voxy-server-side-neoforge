use super::{Job, Substance};

#[derive(Clone, Copy)]
enum Route {
    Scalar,
    Dry,
    Dense,
}

impl Job<'_> {
    // Never advance a stateful graph out of order or assume that negative
    // density alone excludes aquifer water, lava or pressure barriers.
    pub(super) fn certified_air(&mut self, base: [i32; 3], stack: &mut [[f64; 128]]) -> bool {
        let t = self.terrain;
        let [x, y, z] = base;
        if y < t.sea_level || t.graph.has_stateful_queries() { return false; }
        let negative = if let Some(plan) = t.sky {
            y >= plan.ceiling(&t.graph, &mut self.scratch, [x, z], t.min_y, t.min_y + t.height, true)
        } else {
            t.graph.negative_selector(t.final_density, base, &mut self.scratch, stack)
        };
        negative && self.dry_cell(base, false)
    }

    /// Keep the original X/Z/descending-Y order for material queries. In
    /// particular, aquifers can ask for preliminary heights outside the flat
    /// cache lattice. Only the density arithmetic is evaluated in cell order.
    pub(super) fn fill_dense_chunk(
        &mut self,
        x0: i32,
        z0: i32,
        write: &mut impl FnMut(i32, i32, i32, Substance),
    ) -> bool {
        let t = self.terrain;
        if self.beard.is_some() || self.scratch.beard != 0. || t.height > 1024 {
            return false;
        }
        let Some(mut stack) = t
            .graph
            .dense_workspace(t.final_density, x0, z0, &self.scratch)
        else {
            return false;
        };
        let rows = t.height as usize / 8;
        // Only one four-block strip is live (192 KiB at height 384, capped at 512 KiB).
        let mut cells = vec![[0.; 128]; rows * 4];
        let mut routes = vec![Route::Scalar; rows * 4];
        for cx in (x0..x0 + 16).step_by(4) {
            for (i, cell) in cells.iter_mut().enumerate() {
                let base = [
                    cx,
                    t.min_y + 8 * (i % rows) as i32,
                    z0 + 4 * (i / rows) as i32,
                ];
                if self.certified_air(base, &mut stack) {
                    routes[i] = Route::Dry;
                    continue;
                }
                if t.graph
                    .dense_cell(t.final_density, base, &mut self.scratch, &mut stack)
                    .is_none()
                {
                    routes[i] = Route::Scalar;
                    continue;
                }
                *cell = stack[0];
                // Do not speculate about fluid status outside the flat lattice
                // on stateful graphs. Negative density alone is not air.
                routes[i] = if (!t.graph.has_stateful_queries()
                    || t.graph.has_initial_height_plan())
                    && base[1] >= t.sea_level
                    && cell.iter().all(|&v| v <= 0.)
                    && self.dry_cell(base, t.graph.has_stateful_queries())
                {
                    Route::Dry
                } else {
                    Route::Dense
                };
            }
            for x in cx..cx + 4 {
                for z in z0..z0 + 16 {
                    let lane = ((x - cx) * 4 + (z - z0) % 4) as usize;
                    for r in (0..rows).rev() {
                        let i = (z - z0) as usize / 4 * rows + r;
                        let bottom = t.min_y + 8 * r as i32;
                        if matches!(routes[i], Route::Scalar) {
                            for y in (bottom..bottom + 8).rev() {
                                write(x, y, z, self.block([x, y, z]));
                            }
                            continue;
                        }
                        if matches!(routes[i], Route::Dry) {
                            for y in (bottom..bottom + 8).rev() {
                                self.scratch.advance_block();
                                write(x, y, z, Substance::Air);
                            }
                            continue;
                        }
                        for j in (0..8).rev() {
                            let y = bottom + j as i32;
                            self.scratch.advance_block();
                            let p = [x, y, z];
                            let state =
                                self.substance(p, cells[i][16 * j + lane] + self.scratch.beard);
                            let block = self.with_ore(p, state);
                            write(x, y, z, block);
                        }
                    }
                }
            }
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use crate::density::Mode;
    use crate::terrain::Terrain;
    use serde_json::{json, Value};

    fn doc() -> Value {
        serde_json::from_str(include_str!("../../tests/fixtures/worldgen/overworld.json")).unwrap()
    }
    fn gradient() -> Value {
        json!({"type":"minecraft:y_clamped_gradient", "from_y":-64, "to_y":320, "from_value":-1., "to_value":1.})
    }
    fn compare(d: &Value, seed: i64, x0: i32, z0: i32) {
        let t = Terrain::from_document(seed, d).unwrap();
        compare_terrain(&t, x0, z0);
    }

    #[test]
    fn ftf_height_768_and_cached_columns_match_every_scalar_block() {
        let mut d = doc();
        d["settings"]["noise"]["min_y"] = json!(-256);
        d["settings"]["noise"]["height"] = json!(768);
        let router = &mut d["settings"]["noise_router"];
        router["depth"] = json!({"type":"freeterraforged:climate_depth","world_depth":256,"world_height":512});
        let height = json!({"type":"minecraft:cache_2d","argument":{"type":"freeterraforged:cell","field":"height"}});
        router["final_density"] = json!({"type":"minecraft:add","argument1":router["final_density"],"argument2":height});
        let t = Terrain::with_cells(42, &d, Some(crate::freeterraforged_cells::test_cells())).unwrap();
        compare_terrain(&t, -16, 0);
    }

    fn compare_terrain(t: &Terrain, x0: i32, z0: i32) {
        let mut batch = t.job(x0, z0, false).unwrap();
        let mut scalar = t.job(x0, z0, false).unwrap();
        let mut count = 0;
        assert!(batch.fill_dense_chunk(x0, z0, &mut |x, y, z, state| {
            let column = count / t.height;
            assert_eq!(
                [x, y, z],
                [
                    x0 + column / 16,
                    t.min_y + t.height - 1 - count % t.height,
                    z0 + column % 16
                ]
            );
            assert_eq!(state, scalar.block([x, y, z]), "{x} {y} {z}");
            count += 1;
        }));
        assert_eq!(count, t.height * 256);
    }
    #[test]
    fn all_voxels_and_write_order_match_including_ores_and_fluids() {
        let mut d = doc();
        compare(&d, 42, -16, 0);
        compare(&d, -719, 65536, -131072);
        let root = &mut d["settings"]["noise_router"]["final_density"];
        let vertical = json!({"type":"minecraft:cache_2d","argument":gradient()});
        let sheltered = json!({"type":"minecraft:interpolated","argument":{"type":"minecraft:flat_cache","argument":vertical}});
        *root = json!({"type":"minecraft:add","argument1":root.clone(),"argument2":{"type":"minecraft:mul","argument1":0.02,"argument2":sheltered}});
        let t = Terrain::from_document(7, &d).unwrap();
        assert!(t.graph.has_stateful_queries() && t.graph.has_initial_height_plan());
        compare(&d, 7, 16, -32);
    }
    #[test]
    fn dense_values_are_bit_exact_at_mixed_ranges_and_spline_edges() {
        let mut d = doc();
        let root = &mut d["settings"]["noise_router"]["final_density"];
        let correction = json!({"type":"minecraft:spline","spline":{"coordinate":gradient(),"points":[
            {"location":-0.6,"derivative":0.25,"value":0.0},{"location":-0.5,"derivative":0.,"value":0.125}]}});
        *root = json!({"type":"minecraft:add","argument1":{"type":"minecraft:range_choice","input":gradient(),"min_inclusive":-0.25,"max_exclusive":0.32,"when_in_range":-0.0,"when_out_of_range":root.clone()},"argument2":correction});
        let t = Terrain::from_document(-8, &d).unwrap();
        let mut batch = t.job(-16, 0, false).unwrap();
        let mut scalar = t.job(-16, 0, false).unwrap();
        let id = t.final_density;
        let mut stack = t.graph.dense_workspace(id, -16, 0, &batch.scratch).unwrap();
        let mut fallback = 0;
        for y in (-64..320).step_by(8) {
            if t.graph
                .dense_cell(id, [-4, y, 12], &mut batch.scratch, &mut stack)
                .is_none()
            {
                fallback += 1;
                continue;
            }
            for (i, value) in stack[0].iter().enumerate() {
                let i = i as i32;
                let p = [-4 + (i / 4) % 4, y + i / 16, 12 + i % 4];
                scalar.scratch.advance_block();
                assert_eq!(
                    value.to_bits(),
                    scalar.compute(id, p, Mode::Cell).to_bits(),
                    "{p:?}"
                );
            }
        }
        assert!(fallback > 0 && fallback < 6);
        compare(&d, -8, -16, 0);
    }
    #[test]
    fn unsupported_queries_decline_before_writing() {
        let mut d = doc();
        let t = Terrain::from_document(1, &d).unwrap();
        let mut j = t.job(0, 0, false).unwrap();
        let mut never = |_, _, _, _| panic!("partial emission");
        assert!(!j.fill_dense_chunk(1, 0, &mut never));
        j.scratch.set_beard(0.25);
        assert!(!j.fill_dense_chunk(0, 0, &mut never));
        d["settings"]["noise"]["size_horizontal"] = json!(2);
        let t = Terrain::from_document(1, &d).unwrap();
        assert!(!t
            .job(0, 0, false)
            .unwrap()
            .fill_dense_chunk(0, 0, &mut never));
        d["settings"]["noise"]["size_horizontal"] = json!(1);
        d["settings"]["noise_router"]["final_density"] =
            json!({"type":"minecraft:cache_2d","argument":gradient()});
        let t = Terrain::from_document(1, &d).unwrap();
        assert!(!t
            .job(0, 0, false)
            .unwrap()
            .fill_dense_chunk(0, 0, &mut never));
    }
}
