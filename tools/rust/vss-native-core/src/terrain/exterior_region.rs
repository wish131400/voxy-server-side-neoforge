//! Surface-only, closed-bottom regions. Unknown cells are never exposed to
//! the full chunk API. Each visited cell covers any wall touching open space.
use super::{Job, Result, Substance, Terrain};
use std::collections::VecDeque;

const UNKNOWN: u8 = 255;
const CELL: usize = 128;
const ALL: u8 = 63;

impl Terrain {
    /// Header: ten LE state IDs (caller), skipped count, certified air count.
    /// Cells are ordered Y/X/Z, lanes within a cell also Y/X/Z.
    pub(crate) fn exterior_region(
        &self,
        x0: i32,
        z0: i32,
        chunks: usize,
        mut active: impl FnMut() -> Result<bool>,
    ) -> Result<Option<Vec<u8>>> {
        if !(2..=4).contains(&chunks)
            || self.height > 1024
            || (self.cell_width, self.cell_height) != (4, 8)
            || self.graph.has_stateful_queries()
            || self.graph.requires_complete_column_order()
            || self.default_block != "minecraft:stone"
            || self.fluid != Substance::Water
            || [x0, z0]
                .iter()
                .any(|&v| !(-29999984..=29999920).contains(&v) || v % 16 != 0)
        {
            return Ok(None);
        }

        let mut jobs = Vec::with_capacity(chunks * chunks);
        for x in 0..chunks {
            for z in 0..chunks {
                if !active()? {
                    return Ok(None);
                }
                let (bx, bz) = (x0 + 16 * x as i32, z0 + 16 * z as i32);
                let job = self.job(bx, bz, false)?;
                let Some(stack) =
                    self.graph
                        .dense_workspace(self.final_density, bx, bz, &job.scratch)
                else {
                    return Ok(None);
                };
                jobs.push((job, stack));
            }
        }
        let width = chunks * 4;
        let plane = width * width;
        let rows = self.height as usize / 8;
        let count = rows * plane;
        let mut bytes = vec![UNKNOWN; 48 + CELL * count];
        let mut seen = vec![false; count];
        let mut queue = VecDeque::new();
        for x in 0..width {
            for z in 0..width {
                // Seed every side at every height, including underwater openings.
                let edge = x == 0 || z == 0 || x + 1 == width || z + 1 == width;
                for y in (if edge { 0 } else { rows - 1 })..rows {
                    let at = y * plane + x * width + z;
                    queue.push_back(at);
                    seen[at] = true;
                }
            }
        }
        let mut skipped = count as u32;
        let mut air = 0u32;
        while let Some(at) = queue.pop_front() {
            if skipped % 256 == 0 && !active()? {
                return Ok(None);
            }
            let (x, z, y) = (at / width % width, at % width, at / plane);
            let (job, stack) = &mut jobs[x / 4 * chunks + z / 4];
            let base = [
                x0 + 4 * x as i32,
                self.min_y + 8 * y as i32,
                z0 + 4 * z as i32,
            ];
            let start = 48 + at * CELL;
            let faces = job.exterior_cell(base, stack, &mut bytes[start..start + CELL], &mut air);
            skipped -= 1;
            let mut visit = |i: usize| {
                if !seen[i] {
                    seen[i] = true;
                    queue.push_back(i);
                }
            };
            if x > 0 && faces & 1 != 0 {
                visit(at - width)
            }
            if x + 1 < width && faces & 2 != 0 {
                visit(at + width)
            }
            if z > 0 && faces & 4 != 0 {
                visit(at - 1)
            }
            if z + 1 < width && faces & 8 != 0 {
                visit(at + 1)
            }
            if y > 0 && faces & 16 != 0 {
                visit(at - plane)
            }
            if y + 1 < rows && faces & 32 != 0 {
                visit(at + plane)
            }
        }
        bytes[40..44].copy_from_slice(&skipped.to_le_bytes());
        bytes[44..48].copy_from_slice(&air.to_le_bytes());
        Ok(Some(bytes))
    }
}

impl Job<'_> {
    fn exterior_cell(
        &mut self,
        base: [i32; 3],
        stack: &mut [[f64; CELL]],
        out: &mut [u8],
        air: &mut u32,
    ) -> u8 {
        let t = self.terrain;
        if self.certified_air(base, stack) {
            *air += 1;
            out.fill(Substance::Air as u8);
            return ALL;
        }
        let dense = t
            .graph
            .dense_cell(t.final_density, base, &mut self.scratch, stack)
            .is_some();
        if dense
            && base[1] >= t.sea_level
            && stack[0].iter().all(|&v| v <= 0.)
            && self.dry_cell(base, false)
        {
            out.fill(Substance::Air as u8);
            return ALL;
        }
        // Any open lane on a face admits the neighbour, even when separated
        // from the entry face inside this cell. False positives only cost work.
        let mut faces = 0;
        for y in (0..8).rev() {
            for lane in 0..16 {
                let at = y * 16 + lane;
                let p = [
                    base[0] + (lane / 4) as i32,
                    base[1] + y as i32,
                    base[2] + (lane % 4) as i32,
                ];
                let block = if dense {
                    self.scratch.advance_block();
                    let state = self.substance(p, stack[0][at]);
                    self.with_ore(p, state)
                } else {
                    self.block(p)
                };
                out[at] = block as u8;
                if !block.solid() {
                    if lane < 4 {
                        faces |= 1
                    }
                    if lane >= 12 {
                        faces |= 2
                    }
                    if lane % 4 == 0 {
                        faces |= 4
                    }
                    if lane % 4 == 3 {
                        faces |= 8
                    }
                    if y == 0 {
                        faces |= 16
                    }
                    if y == 7 {
                        faces |= 32
                    }
                }
            }
        }
        faces
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn sealed_core_and_side_open_water_are_distinct() {
        let mut doc: serde_json::Value =
            serde_json::from_str(include_str!("../../tests/fixtures/worldgen/overworld.json"))
                .unwrap();
        let settings = &mut doc["settings"];
        settings["ore_veins_enabled"] = json!(false);
        settings["aquifers_enabled"] = json!(false);
        // Open horizontal slit below a solid roof. Top-down stopping would miss it.
        settings["noise_router"]["final_density"] = json!({"type":"minecraft:range_choice",
            "input":{"type":"minecraft:y_clamped_gradient","from_y":-64,"to_y":320,"from_value":-64.0,"to_value":320.0},
            "min_inclusive":0.0,"max_exclusive":1.0,"when_in_range":-1.0,"when_out_of_range":1.0});
        let t = Terrain::from_document(42, &doc).unwrap();
        let b = t
            .exterior_region(-32, -32, 2, || Ok(true))
            .unwrap()
            .unwrap();
        let lane = |x: usize, y: usize, z: usize| {
            b[48 + ((y / 8 * 8 + x / 4) * 8 + z / 4) * 128 + y % 8 * 16 + x % 4 * 4 + z % 4]
        };
        assert_eq!(lane(16, 64, 16), Substance::Water as u8);
        assert_eq!(lane(16, 63, 16), Substance::Default as u8);
        assert_eq!(lane(16, 32, 16), UNKNOWN);
        assert_eq!(lane(0, 32, 16), Substance::Default as u8);
        assert!(t.exterior_region(0, 0, 1, || Ok(true)).unwrap().is_none());
        let mut polls = 0;
        assert!(t
            .exterior_region(0, 0, 2, || {
                polls += 1;
                Ok(polls < 6)
            })
            .unwrap()
            .is_none());
        assert_eq!(polls, 6);
    }

    #[test]
    fn every_retained_lane_matches_full_chunk() {
        let doc =
            serde_json::from_str(include_str!("../../tests/fixtures/worldgen/overworld.json"))
                .unwrap();
        let t = Terrain::from_document(303030, &doc).unwrap();
        let b = t.exterior_region(-16, 0, 2, || Ok(true)).unwrap().unwrap();
        for x0 in [-16, 0] {
            for z0 in [0, 16] {
                t.job(x0, z0, false)
                    .unwrap()
                    .fill_chunk(x0, z0, |x, y, z, s| {
                        let (x, y, z) = ((x + 16) as usize, (y - t.min_y) as usize, z as usize);
                        let code = b[48
                            + ((y / 8 * 8 + x / 4) * 8 + z / 4) * 128
                            + y % 8 * 16
                            + x % 4 * 4
                            + z % 4];
                        if code != UNKNOWN {
                            assert_eq!(code, s as u8, "{x} {y} {z}");
                        }
                    });
            }
        }
    }
}
