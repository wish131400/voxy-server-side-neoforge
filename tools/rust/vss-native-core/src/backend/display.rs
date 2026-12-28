//! Display-only surface records. Approximation never enters exact block,
//! chunk caches. Only explicitly visual vegetation may use this proxy ground.
//! Unhandled rules and liquid settings fall back.
use super::*;
const DISPLAY: i32 = (1 << 26) | (1 << 27) | (1 << 28);

// Experimental visual-envelope sampling.  Level two uses four-block sample
// spacing, where the player usually cannot resolve every interior column.  The
// perimeter remains exact so neighbouring tiles keep a shared seam.  Keep the
// thresholds deliberately small; this is a visual approximation, never an
// authorization to change the exact terrain cache.
const EXPERIMENTAL_MAX_STEP: i32 = 4;
const EXPERIMENTAL_HEIGHT_RESIDUAL: f64 = 0.75;
const EXPERIMENTAL_COLOR_CHANNEL_DELTA: i32 = 12;

fn color_close(a: i32, b: i32) -> bool {
    let a = a as u32;
    let b = b as u32;
    [0, 8, 16, 24].into_iter().all(|shift| {
        let left = ((a >> shift) & 0xff) as i32;
        let right = ((b >> shift) & 0xff) as i32;
        (left - right).abs() <= EXPERIMENTAL_COLOR_CHANNEL_DELTA
    })
}

fn bilinear_color(corners: [i32; 4], x: f64, z: f64) -> i32 {
    let mut result = 0u32;
    for shift in [0, 8, 16, 24] {
        let c00 = ((corners[0] as u32 >> shift) & 0xff) as f64;
        let c10 = ((corners[1] as u32 >> shift) & 0xff) as f64;
        let c01 = ((corners[2] as u32 >> shift) & 0xff) as f64;
        let c11 = ((corners[3] as u32 >> shift) & 0xff) as f64;
        let top = c00 * (1. - x) + c10 * x;
        let bottom = c01 * (1. - x) + c11 * x;
        result |= ((top * (1. - z) + bottom * z).round().clamp(0., 255.) as u32) << shift;
    }
    result as i32
}

#[cfg(test)]
mod admission_probe {
    use super::*;
    #[test]
    #[ignore = "requires VSS_DISPLAY_DOCUMENT; offline benchmark admission diagnosis"]
    fn benchmark_admission() {
        let path = std::env::var("VSS_DISPLAY_DOCUMENT").unwrap();
        let doc = serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap();
        let seed = std::env::var("VSS_DISPLAY_SEED").ok().map(|s|s.parse().unwrap()).unwrap_or(0);
        let world = World::new(seed, 0, doc).unwrap();
        let t = &world.terrain;
        let mut scratch = t.graph.raw_scratch().unwrap();
        for tile in 0..16 {
            let (x,z) = (100000 + tile * 2048, 100000);
            let mut q = zoom_quart(world.zoom_seed, [x + 8, t.sea_level + 1, z + 8]);
            q[1] = q[1].clamp(t.min_y >> 2, (t.min_y+t.height-1)>>2);
            let name = world.source.sample(&t.graph,q,&mut scratch,&mut None);
            eprintln!("tile={tile} x={x} z={z} hint={name} summary_safe={} admitted={}",
                world.surface.display_safe_for_biome(&world.palette,Some(name)), world.display_biomes.contains(name));
            if !world.display_biomes.contains(name) {
                let mut job=t.job(x,z,false).unwrap();
                let floor=job.density_surface(x,z).map_or(t.min_y,|y|y+1);
                let q=zoom_quart(world.zoom_seed,[x,floor,z]);
                let actual=world.source.sample(&t.graph,q,&mut scratch,&mut None);
                let row=world.surface_points(&[(x,z)]).unwrap()[0];
                eprintln!("  density_floor={floor} actual={actual} exact={:?}",&row.values[..3]);
            }
        }
    }
}

/// Bounded FIFO for independent display columns. Updating an existing column never
/// consumes another slot; overflow evicts one entry rather than the whole horizon.
pub(super) struct DisplayColumns {
    values: rustc_hash::FxHashMap<(i32, i32), SurfaceColumn>,
    order: std::collections::VecDeque<(i32, i32)>,
    capacity: usize,
    pub(super) evictions: u64,
}
impl DisplayColumns {
    pub(super) fn new(capacity: usize) -> Self {
        Self { values: rustc_hash::FxHashMap::default(), order: std::collections::VecDeque::new(), capacity, evictions: 0 }
    }
    pub(super) fn get(&self, key: &(i32, i32)) -> Option<&SurfaceColumn> { self.values.get(key) }
    pub(super) fn contains_key(&self, key: &(i32, i32)) -> bool { self.values.contains_key(key) }
    pub(super) fn insert(&mut self, key: (i32, i32), value: SurfaceColumn) {
        if let Some(old) = self.values.get_mut(&key) { *old = value; return; }
        if self.capacity == 0 { return; }
        while self.values.len() >= self.capacity {
            if let Some(old) = self.order.pop_front() { self.values.remove(&old); self.evictions += 1; }
        }
        self.order.push_back(key);
        self.values.insert(key, value);
    }
    pub(super) fn clear(&mut self) { self.values.clear(); self.order.clear(); }
}

impl World {
    /// The surface pass visits blocks from the top down. With open water
    /// at sea level the iceberg prefix has no dependency on the sea floor,
    /// slope or neighbours. Prove both biome lookups independent of R-tree
    /// history before skipping those earlier queries.
    fn iceberg_record(
        &self,
        x: i32,
        z: i32,
        job: &mut Job<'_>,
        scratch: &mut crate::density::Scratch,
    ) -> Result<Option<SurfaceColumn>> {
        let t = &self.terrain;
        let sea = t.sea_level;
        if job.display || job.beard.is_some() || t.graph.legacy
            || t.graph.requires_complete_column_order() || sea - 6 < t.min_y
        {
            return Ok(None);
        }
        let mut biome = |y| {
            let mut q = zoom_quart(self.zoom_seed, [x, y, z]);
            q[1] = q[1].clamp(t.min_y >> 2, (t.min_y + t.height - 1) >> 2);
            self.source.unambiguous(&t.graph, q, scratch)
        };
        let Some(name @ ("minecraft:frozen_ocean" | "minecraft:deep_frozen_ocean")) = biome(sea)
        else {
            return Ok(None);
        };
        let Some((top, Substance::Water)) = job.surface_top(x, z) else {
            return Ok(None);
        };
        if top + 1 != sea {
            return Ok(None);
        }
        let b = self.biomes.get(name).ok_or("missing frozen ocean biome")?;
        let melt = self.colors.temperature(b, [x, 63, z]) > 0.1;
        let min = self.surface.min_surface(job, x, z, self.surface.depth(&t.graph, x, z));
        let mut v = Volume::new([x, t.min_y, z], [1, t.height as usize, 1], self.palette.clone())?;
        // The deepest material is six below the first solid block. Tentatively
        // fill that prefix with water, then verify only the part actually read.
        for y in sea - 6..sea {
            v.set([x, y, z], self.base_ids[Substance::Water as usize]);
        }
        self.surface.frozen(&t.graph, &mut v, x, z, sea, min.max(sea - 6), sea, melt);
        let floor = v.height(x, z, false);
        if floor <= sea || v.incomplete
            || (floor - 7..sea - 1).any(|y| job.block([x, y, z]) != Substance::Water)
        {
            return Ok(None);
        }
        let Some(color) = biome(floor) else {
            return Ok(None);
        };
        let materials = [1, 2, 7].map(|dy| v.get([x, floor - dy, z]));
        if self.palette.fluid(materials[0]) || self.palette.is_air(materials[0]) {
            return Ok(None);
        }
        Ok(Some(self.record_surface_biome(x, z, floor, floor, 0, materials, color)?))
    }


    fn display_hint_eligible(&self, name: &str) -> bool {
        !Surface::eroded_biome(name) && (self.display_biomes.contains(name)
            || self.surface.display_may_be_safe(&self.palette, name))
    }

    fn display_biome_at(&self, name: &str, x: i32, z: i32) -> bool {
        if Surface::eroded_biome(name) { return false; }
        if self.display_biomes.contains(name) { return true; }
        if matches!(name, "minecraft:frozen_ocean" | "minecraft:deep_frozen_ocean")
            && self.surface.iceberg_noise(&self.terrain.graph,x,z)>1.8 { return false; }
        // Hole is X/Z-only. Prove the current column's reachable writes instead
        // of excluding a whole biome for fluid/air branches inactive in this column.
        self.surface.display_safe_at(&self.palette,name,&self.terrain.graph,x,z)
    }

    /// Keep a caller's sparse reuse mask without destroying the regular grid.
    /// Known Java records are not replaced; fallback evaluates only missing cells.
    pub fn display_grid(&self, x: i32, z: i32, step: i32, missing: u64) -> Result<Vec<SurfaceColumn>> {
        self.check_active()?;
        if !(1..=EXPERIMENTAL_MAX_STEP).contains(&step) {
            return Err("display grid spacing".into());
        }
        let mut points = Vec::with_capacity(64);
        for i in 0..64 {
            let xx = x.checked_add(i % 8 * step).ok_or("display grid coordinates")?;
            let zz = z.checked_add(i / 8 * step).ok_or("display grid coordinates")?;
            if xx.abs_diff(0) > 29999990 || zz.abs_diff(0) > 29999990 {
                return Err("display grid coordinates".into());
            }
            points.push((xx, zz));
        }
        if missing == u64::MAX { return self.display_points(&points); }
        let mut observed = None;
        let count = missing.count_ones();
        let probes = if step >= 4 { 36 } else { 32 };
        if count > probes && !self.terrain.graph.requires_complete_column_order() {
            if let Some(grid) = self.adaptive_display_grid(&points, &mut observed)? {
                self.display_queries[0].fetch_add(count as u64, Ordering::Relaxed);
                self.display_queries[2].fetch_add(1, Ordering::Relaxed);
                return Ok(grid);
            }
        }
        let mut result = vec![SurfaceColumn { values: [0; 10] }; 64];
        let known = Self::restore_probes(observed, &mut result);
        let known = self.flat_interiors(&points, &mut result, known, missing)?;
        let indices: Vec<_> = (0..64).filter(|&i| missing & !known & (1u64 << i) != 0).collect();
        let requests: Vec<_> = indices.iter().map(|&i| points[i]).collect();
        for (i, value) in indices.into_iter().zip(self.display_points(&requests)?) {
            result[i] = value;
        }
        Ok(result)
    }

    pub fn display_points(&self, points: &[(i32, i32)]) -> Result<Vec<SurfaceColumn>> {
        self.display_points_impl(points, None)
    }

    pub fn display_with_heights(&self, points: &[(i32, i32)], heights: &[i32]) -> Result<Vec<SurfaceColumn>> {
        let t = &self.terrain;
        if heights.len() != points.len() || heights.iter().any(|&h|
            h != i32::MIN && (h < t.min_y || h > t.min_y + t.height)) {
            return Err("display height range".into());
        }
        self.display_points_impl(points, Some(heights))
    }

    fn display_points_impl(&self, points: &[(i32, i32)], heights: Option<&[i32]>) -> Result<Vec<SurfaceColumn>> {
        let _total_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[0]);
        self.check_active()?;
        self.display_queries[0].fetch_add(points.len() as u64, Ordering::Relaxed);
        if points.len() > 64
            || points
                .iter()
                .any(|&(x, z)| x.abs_diff(0) > 29999990 || z.abs_diff(0) > 29999990)
        {
            return Err("display batch outside range".into());
        }
        if self.terrain.graph.requires_complete_column_order() {
            return self.surface_points(points);
        }
        // Warm display grids return immediately, without probing the same
        // perimeter a second time or constructing chunk query groups.
        {
            let _cache_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[1]);
            let cache = self
                .display_columns
                .lock()
                .map_err(|_| "display cache lock")?;
            if let Some(rows) = points
                .iter()
                .map(|p| cache.get(p).copied())
                .collect::<Option<Vec<_>>>()
            {
                self.display_queries[1].fetch_add(points.len() as u64, Ordering::Relaxed);
                return Ok(rows);
            }
        }
        let adaptive_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[2]);
        let generation = self.color_generation.load(Ordering::Acquire);
        let mut observed = None;
        let adaptive = self.adaptive_display_grid(points, &mut observed)?;
        adaptive_scope.finish();
        if let Some(grid) = adaptive {
            self.display_queries[2].fetch_add(1, Ordering::Relaxed);
            return Ok(grid);
        }
        let mut result = vec![SurfaceColumn { values: [0; 10] }; points.len()];
        let known = Self::restore_probes(observed, &mut result);
        let known = self.flat_interiors(points, &mut result, known, u64::MAX)?;
        let group_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[3]);
        let mut groups = std::collections::BTreeMap::<_, Vec<_>>::new();
        let mut cached = known;
        {
            let cache = self
                .display_columns
                .lock()
                .map_err(|_| "display cache lock")?;
            for (i, &(x, z)) in points.iter().enumerate() {
                if known & (1u64 << i) != 0 { continue; }
                if let Some(value) = cache.get(&(x, z)).copied() {
                    cached |= 1u64 << i;
                    result[i] = value;
                } else {
                    groups.entry((x >> 4, z >> 4)).or_default().push(i);
                }
            }
        }
        let hits = (cached ^ known).count_ones();
        if hits != 0 { self.display_queries[1].fetch_add(hits as u64, Ordering::Relaxed); }
        group_scope.finish();
        // This workspace is used only by biome routing/record colors in Raw mode.
        // Density traversal keeps its separate Job workspace. Reuse one lazy
        // Raw workspace across chunk groups instead of allocating a full graph per group.
        let mut biome_scratch = None;
        // Widely spaced grid points visit many chunks only once. A single
        // batch-local workspace avoids allocating/freeing graph-sized vectors
        // and rotating the eight-chunk dense-query cache for every such point.
        let sparse_batch = groups.len() >= 8 && groups.values().all(|indices| indices.len() <= 4);
        let mut sparse_work: Option<Job<'_>> = None;
        // Keep tie-aware quart lookups across special columns in this batch.
        // A regular display hit never needs this exact-surface workspace.
        let mut fallback_biomes = None;
        for ((cx, cz), mut indices) in groups {
            self.check_active()?;
            let hint_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[4]);
            let eligible = !self.terrain.graph.requires_complete_column_order()
                && !self.adjustments.contains_key(&(cx, cz));
            if biome_scratch.is_none() { biome_scratch = Some(self.take_raw_work()?); }
            let scratch = biome_scratch.as_mut().unwrap();
            // This hint only selects the exact route; it can never authorize
            // an approximation. Avoid per-column speculative work in regions
            // whose surface biome does not support material summaries.
            let t = &self.terrain;
            let mut q = zoom_quart(self.zoom_seed, [cx * 16 + 8, t.sea_level + 1, cz * 16 + 8]);
            q[1] = q[1].clamp(t.min_y >> 2, (t.min_y + t.height - 1) >> 2);
            let hint = self.source.sample(&t.graph, q, scratch, &mut None);
            hint_scope.finish();
            if !eligible || !self.display_hint_eligible(hint) {
                let _fallback_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[7]);
                self.display_queries[3].fetch_add(indices.len() as u64, Ordering::Relaxed);
                let missing: Vec<_> = indices.iter().map(|&i| points[i]).collect();
                for (i, row) in indices.into_iter().zip(self.surface_points(&missing)?) {
                    result[i] = row;
                }
                continue;
            }
            let job_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[5]);
            let mut job = if sparse_batch {
                match sparse_work.take() {
                    Some(mut job) => { job.reset_display_chunk(cx * 16, cz * 16)?; job }
                    None => self.terrain.job(cx * 16, cz * 16, false)?,
                }
            } else if eligible {
                // Only move entries under the lock. A cold graph setup can be expensive.
                let parked = {
                    let mut pool = self.display_work.lock().map_err(|_| "display work lock")?;
                    if let Some(i) = pool.iter().position(|(key, _)| *key == (cx, cz)) {
                        pool.remove(i)
                    } else if pool.len() >= 8 {
                        pool.pop_front()
                    } else { None }
                };
                match parked {
                    Some((key, work)) => {
                        let mut job = Job::resume(&self.terrain, work);
                        if key != (cx, cz) { job.reset_display_chunk(cx * 16, cz * 16)?; }
                        job
                    }
                    None => self.terrain.job(cx * 16, cz * 16, false)?,
                }
            } else {
                self.terrain.job(cx * 16, cz * 16, false)?
            };
            job.display = eligible;
            if eligible {
                indices.sort_by_key(|&i| (points[i].0.div_euclid(t.cell_width),points[i].1.div_euclid(t.cell_width)));
            }
            // Whole-cell bounds pay off only when multiple requested columns
            // share a horizontal noise cell. Sparse grids keep column bounds.
            job.reuse_density_cells = indices.windows(2).any(|pair| {
                let (a,b) = (points[pair[0]],points[pair[1]]);
                a.0.div_euclid(t.cell_width) == b.0.div_euclid(t.cell_width)
                    && a.1.div_euclid(t.cell_width) == b.1.div_euclid(t.cell_width)
            });
            job.scratch.enable_dense_corners(job.reuse_density_cells);
            job.beard = self.adjustments.get(&(cx, cz));
            self.attach_tops(&mut job);

            job_scope.finish();
            for i in indices {
                self.check_active()?;
                let (x, z) = points[i];
                // The requested view determines the result. Exact cache warmth must not
                // change visual ground or the placement of model vegetation.
                let row = match if eligible {
                        let hint = heights.map(|hs| hs[i]).filter(|&h| h != i32::MIN);
                        if hint.is_some() && job.display {
                            self.display_density_record(x, z, &mut job, scratch, hint)?
                        } else {
                            self.display_record(x, z, &mut job, scratch)?
                        }
                    } else {
                        None
                    } {
                        Some(mut row) => {
                            row.values[3] |= DISPLAY;
                            row
                        }
                        None => {
                            self.display_queries[3].fetch_add(1, Ordering::Relaxed);
                            // Share the existing job instead of allocating a
                            // second context and redoing the same column walk.
                            let _fallback_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[7]);
                            let display = job.display;
                            job.display = false;
                            // Only consult exact caches after the display policy declined.
                            let row = if let Some(row) = self.cached_surface_point(x, z)? {
                                row
                            } else if let Some(row) = self.iceberg_record(x, z, &mut job, scratch)? {
                                self.store_surface_result(x, z, row, generation)?
                            } else {
                                // Ordered graphs already left via surface_points.
                                let biomes = fallback_biomes.get_or_insert_with(exterior::SurfaceBiomes::default);
                                self.generate_surface_cached(x, z, &mut job, scratch, biomes)?
                            };
                            job.display = display;
                            row
                        }
                };
                result[i] = row;
            }
            if sparse_batch {
                sparse_work = Some(job);
            } else if eligible {
                let work = job.park();
                if work.retained_bytes() <= 2 * 1024 * 1024 {
                    let mut pool = self.display_work.lock().map_err(|_| "display work lock")?;
                    let retired = if pool.len() >= 8 { pool.pop_front() } else { None };
                    pool.push_back(((cx, cz), work));
                    drop(pool);
                    drop(retired);
                }
            }
        }
        if let Some(work) = biome_scratch { self.return_raw_work(work)?; }
        let _store_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[8]);
        let mut cache = self
            .display_columns
            .lock()
            .map_err(|_| "display cache lock")?;
        if generation == self.color_generation.load(Ordering::Acquire) {
            for (i, (&p, &value)) in points.iter().zip(&result).enumerate() {
                if cached & (1u64 << i) == 0 { cache.insert(p, value); }
            }
        }
        Ok(result)
    }

    fn display_record(
        &self,
        x: i32,
        z: i32,
        job: &mut Job<'_>,
        scratch: &mut crate::density::Scratch,
    ) -> Result<Option<SurfaceColumn>> {
        let t = &self.terrain;
        if job.display {
            return self.display_density_record(x, z, job, scratch, None);
        }
        let Some((mut y, mut block)) = job.surface_top(x, z) else {
            return Ok(None);
        };
        let top = y + 1;
        let mut top_q = zoom_quart(self.zoom_seed, [x, top, z]);
        top_q[1] = top_q[1].clamp(t.min_y >> 2, (t.min_y + t.height - 1) >> 2);
        let top_name = self.source.sample(&t.graph, top_q, scratch, &mut None);
        // A conservative route hint: choosing the exact fallback is safe even
        // if the water floor later selects a different biome. Avoid traversing
        // the liquid column twice for swamps, icebergs and geometry rules.
        if !self.display_biome_at(top_name, x, z) {
            return Ok(None);
        }
        let (mut fluid_y, mut fluid) = (top, 0);
        // Retain the actual aquifer result, including elevated lakes and dry
        // pools. Only scan to the first solid floor, never through the crust.
        while !block.solid() {
            if fluid == 0 && matches!(block, Substance::Water | Substance::Lava) {
                fluid = if block == Substance::Lava { 2 } else { 1 };
                fluid_y = y + 1;
            }
            y -= 1;
            if y < t.min_y {
                return Ok(None);
            }
            block = job.block([x, y, z]);
        }
        let floor = y + 1;
        if fluid == 0 {
            fluid_y = floor;
        }
        let mut q = zoom_quart(self.zoom_seed, [x, floor, z]);
        q[1] = q[1].clamp(t.min_y >> 2, (t.min_y + t.height - 1) >> 2);
        let name = if q == top_q {
            top_name
        } else {
            self.source.sample(&t.graph, q, scratch, &mut None)
        };
        if !self.display_biome_at(name, x, z) {
            return Ok(None);
        }
        let biome = self.biomes.get(name).ok_or("missing display biome")?;
        // Summarize the three visible material depths instead of filling a
        // column and locating four independent neighbour tops. Steep rules
        // retain a local density slope test, with the same original graph.
        let materials = self.surface.display_materials(
            t,
            x,
            z,
            floor,
            if fluid == 0 { i32::MIN } else { fluid_y },
            name,
            biome,
            &self.colors,
            || job.display_steep(x, y, z),
        );
        if materials
            .iter()
            .any(|&id| self.palette.is_air(id) || self.palette.fluid(id))
        {
            return Ok(None);
        }
        Ok(Some(self.record_surface(
            x, z, floor, fluid_y, fluid, materials, scratch, &mut None,
        )?))
    }

    /// Visual envelope: preserve the graph's Cell interpolation and highest
    /// density boundary, but omit aquifer pressure, ore and vertical liquid
    /// traversal. For ordinary fluid routers, display the configured sea plane.
    /// This intentionally differs from final block generation (dry depressions
    /// and perched aquifers), and must never populate the exact point cache.
    /// Custom fluid routers validate the exposed fluid band and fall back on
    /// disagreement. This local check cannot detect detached lakes far above
    /// the band. Stateful graphs, structures and geometry-changing surface
    /// rules retain the existing path.
    fn display_density_record(
        &self, x: i32, z: i32, job: &mut Job<'_>,
        scratch: &mut crate::density::Scratch, hint: Option<i32>,
    ) -> Result<Option<SurfaceColumn>> {
        let _record_scope = crate::prof::Scope::new(&crate::prof::DISPLAY[6]);
        let t = &self.terrain;
        let boundary_scope=crate::prof::Scope::new(&crate::prof::DISPLAY[9]);
        let floor = job.density_surface_guided(x, z, hint).map_or(t.min_y, |y| y + 1);
        boundary_scope.finish();
        let biome_scope=crate::prof::Scope::new(&crate::prof::DISPLAY[10]);
        let (fluid_y, fluid) = t.preview_fluid(floor);
        // A dry basin below sea level needs its real floor and local water level.
        if fluid == 1 && !job.preview_has_water(x, fluid_y - 1, z) {
            return Ok(None);
        }
        if floor != t.min_y && !self.display_liquids_supported()
            && !job.display_fluid_band_matches(x, z, floor, fluid_y, fluid) {
            return Ok(None);
        }
        let mut q = zoom_quart(self.zoom_seed, [x, floor, z]);
        q[1] = q[1].clamp(t.min_y >> 2, (t.min_y + t.height - 1) >> 2);
        let name = self.source.sample(&t.graph, q, scratch, &mut None);
        if !self.display_biome_at(name, x, z) { return Ok(None); }
        // Reuse the exact biome query already required by surface admission.
        // Floor and liquid colors may use different quart Y: retain both identities.
        let record_name = if fluid != 0 {
            let mut water_q = zoom_quart(self.zoom_seed, [x, fluid_y - 1, z]);
            water_q[1] = water_q[1].clamp(t.min_y >> 2, (t.min_y + t.height - 1) >> 2);
            if water_q != q {
                let water_name=self.source.sample(&t.graph, water_q, scratch, &mut None);
                if !self.display_biome_at(water_name,x,z) { return Ok(None); }
                water_name
            } else {name}
        } else {name};
        biome_scope.finish();
        let material_scope=crate::prof::Scope::new(&crate::prof::DISPLAY[11]);
        let biome = self.biomes.get(name).ok_or("missing display biome")?;
        let materials = if floor == t.min_y {
            [self.palette.air; 3]
        } else {
            self.surface.display_materials(t, x, z, floor,
                if fluid == 0 { i32::MIN } else { fluid_y }, name, biome,
                &self.colors, || job.display_steep(x, floor - 1, z))
        };
        if floor != t.min_y && materials.iter().any(|&id| self.palette.is_air(id) || self.palette.fluid(id)) {
            return Ok(None);
        }
        material_scope.finish();
        let _color_scope=crate::prof::Scope::new(&crate::prof::DISPLAY[12]);
        let row = self.record_surface_biome(x, z, floor, fluid_y, fluid, materials, record_name)?;
        self.display_queries[4].fetch_add(1, Ordering::Relaxed);
        Ok(Some(row))
    }

    pub fn display_query_stats(&self) -> [u64; 6] {
        let evictions = self.display_columns.lock().map(|c| c.evictions).unwrap_or(0);
        [self.display_queries[0].load(Ordering::Relaxed), self.display_queries[1].load(Ordering::Relaxed),
         self.display_queries[2].load(Ordering::Relaxed), self.display_queries[3].load(Ordering::Relaxed), evictions,
         self.display_queries[4].load(Ordering::Relaxed)]
    }

    // Rejected interpolation still leaves exact display observations for this request.
    fn restore_probes(observed: Option<(u64,Vec<SurfaceColumn>)>, result: &mut [SurfaceColumn]) -> u64 {
        let Some((mask, rows)) = observed else { return 0; };
        let mut bits = mask;
        for row in rows {
            result[bits.trailing_zeros() as usize] = row;
            bits &= bits - 1;
        }
        mask
    }

    // A mixed 8x8 window can still contain flat, uniform 4x4 quadrants.
    // Only reuse all ten fields when all nine local probes agree. These
    // fills join the local mask, never the cache of independent samples.
    fn flat_interiors(
        &self,
        points: &[(i32, i32)],
        rows: &mut [SurfaceColumn],
        known: u64,
        missing: u64,
    ) -> Result<u64> {
        if known == 0 || points.len() != 64 || points[1].0 - points[0].0 != 4 {
            return Ok(known);
        }
        let mut filled = known;
        let mut work = None;
        let t = &self.terrain;
        for base in [0, 4, 32, 36] {
            let quadrant = 0x0f0f0f0fu64 << base;
            let mut probes = known & quadrant;
            let mut holes = missing & quadrant & !known;
            if probes.count_ones() != 9 || holes == 0 {
                continue;
            }
            let row = rows[probes.trailing_zeros() as usize];
            if row.values[3] != DISPLAY || row.values[2] != 0 || row.values[0] <= t.sea_level {
                continue;
            }
            while probes != 0 && rows[probes.trailing_zeros() as usize].values == row.values {
                probes &= probes - 1;
            }
            if probes != 0 {
                continue;
            }
            if work.is_none() {
                work = Some(self.take_raw_work()?);
            }
            let scratch = work.as_mut().unwrap();
            let mut biome = |i: usize| {
                let (x, z) = points[i];
                let mut q = zoom_quart(self.zoom_seed, [x, row.values[0], z]);
                q[1] = q[1].clamp(t.min_y >> 2, (t.min_y + t.height - 1) >> 2);
                self.source.unambiguous(&t.graph, q, scratch)
            };
            let Some(name) = biome((known & quadrant).trailing_zeros() as usize) else {
                continue;
            };
            if Surface::geometry_biome(name) {
                continue;
            }
            while holes != 0 {
                let i = holes.trailing_zeros() as usize;
                let (x, z) = points[i];
                if biome(i) == Some(name) && self.display_biome_at(name, x, z) {
                    rows[i] = row;
                    filled |= 1u64 << i;
                }
                holes &= holes - 1;
            }
        }
        if let Some(scratch) = work {
            self.return_raw_work(scratch)?;
        }
        Ok(filled)
    }


    fn adaptive_display_grid(&self, points: &[(i32, i32)], observed: &mut Option<(u64,Vec<SurfaceColumn>)>) -> Result<Option<Vec<SurfaceColumn>>> {
        if points.len() != 64
            || points
                .iter()
                .any(|&(x, z)| self.adjustments.contains_key(&(x >> 4, z >> 4)))
        {
            return Ok(None);
        }
        let (x, z) = points[0];
        let step = points[1].0 - x;
        if !(1..=EXPERIMENTAL_MAX_STEP).contains(&step)
            || !points
                .iter()
                .enumerate()
                .all(|(i, &p)| p == (x + (i % 8) as i32 * step, z + (i / 8) as i32 * step))
        {
            return Ok(None);
        }
        // Keep the process-local escape hatch before any experimental probes
        // are evaluated, so the strict A/B path has the same work as the
        // pre-experiment step<=2 admission.
        if step > 2 && std::env::var_os("VSS_STRICT_DISPLAY").is_some() {
            return Ok(None);
        }
        // Borders are exact display queries so adjacent batches always share
        // the same seam. Four centre probes reject curvature/material changes.
        let indices: Vec<_> = (0..64)
            .filter(|i| {
                let x = i % 8;
                let z = i / 8;
                x == 0 || x == 7 || z == 0 || z == 7
                    || ((x == 3 || x == 4) && (z == 3 || z == 4))
                    // Four extra probes are only needed for the new step=4
                    // path. They catch a narrow interior ridge without
                    // turning the grid back into a full 64-point query.
                    || (step >= 4 && (x == 2 || x == 5) && (z == 2 || z == 5))
            })
            .collect();
        let probes: Vec<_> = indices.iter().map(|&i| points[i]).collect();
        // A previously exact point has different provenance flags. Evaluate
        // probes consistently under the visual policy; the Java caller still
        // retains its exact cells, and these results never enter exact caches.
        let values = self.display_points_impl(&probes, None)?;
        let mask = indices.iter().fold(0u64, |bits, &i| bits | (1u64 << i));
        *observed = Some((mask, values));
        let values = &observed.as_ref().unwrap().1;
        let first = values[0].values;
        if first[3] & (1 << 29) != 0
            || first[3] & (1 << 26) == 0
            || values.iter().any(|r| {
                // Fluid kind, snow/ice/empty flags and the three visible
                // material layers remain exact. Only smoothly varying colour
                // summaries may use the visual envelope.
                r.values[2] != first[2]
                    || r.values[3] != first[3]
                    || r.values[4..7] != first[4..7]
                    || (first[2] != 0 && r.values[1] != first[1])
                    || if step >= 4 {
                        (7..10).any(|i| !color_close(r.values[i], first[i]))
                    } else {
                        r.values[7..10] != first[7..10]
                    }
            })
        {
            return Ok(None);
        }
        let mut result = vec![SurfaceColumn { values: first }; 64];
        for (&i, &v) in indices.iter().zip(values) {
            result[i] = v;
        }
        let heights = [
            result[0].values[0],
            result[7].values[0],
            result[56].values[0],
            result[63].values[0],
        ];
        let height = |i: usize| {
            let x = (i % 8) as f64 / 7.;
            let z = (i / 8) as f64 / 7.;
            heights[0] as f64 * (1. - x) * (1. - z)
                + heights[1] as f64 * x * (1. - z)
                + heights[2] as f64 * (1. - x) * z
                + heights[3] as f64 * x * z
        };
        let height_residual = if step >= 4 {
            EXPERIMENTAL_HEIGHT_RESIDUAL
        } else {
            0.5
        };
        if indices
            .iter()
            .any(|&i| (result[i].values[0] as f64 - height(i)).abs() > height_residual)
        {
            return Ok(None);
        }
        let colors = [
            [result[0].values[7], result[7].values[7], result[56].values[7], result[63].values[7]],
            [result[0].values[8], result[7].values[8], result[56].values[8], result[63].values[8]],
            [result[0].values[9], result[7].values[9], result[56].values[9], result[63].values[9]],
        ];
        for i in 0..64 {
            if mask & (1u64 << i) == 0 {
                let y = height(i).round() as i32;
                result[i].values[0] = y;
                result[i].values[1] = if first[2] == 0 { y } else { first[1] };
                let x = (i % 8) as f64 / 7.;
                let z = (i / 8) as f64 / 7.;
                for (channel, corners) in colors.iter().enumerate() {
                    result[i].values[7 + channel] = bilinear_color(*corners, x, z);
                }
            }
        }
        // A Hole proof belongs to one column. Interpolation cannot transfer it
        // from a safe perimeter to an unprobed lava/air or geometry column.
        if self.surface.conditional_display() {
            let t = &self.terrain;
            let mut scratch = t.graph.raw_scratch()?;
            for i in 0..64 {
                if mask & (1u64 << i) != 0 { continue; }
                let (x,z) = points[i];
                for y in [result[i].values[0], result[i].values[1] - 1] {
                    let mut q = zoom_quart(self.zoom_seed,[x,y,z]);
                    q[1] = q[1].clamp(t.min_y >> 2,(t.min_y+t.height-1) >> 2);
                    let name = self.source.sample(&t.graph,q,&mut scratch,&mut None);
                    if !self.display_biome_at(name,x,z) { return Ok(None); }
                    if result[i].values[2] == 0 { break; }
                }
            }
        }
        // Interpolated interiors are not placed in the per-point cache: other
        // grid alignments must obtain their own shared border observations.
        Ok(Some(result))
    }

    fn display_liquids_supported(&self) -> bool {
        *self
            .display_liquids
            .get_or_init(|| self.check_display_liquids())
    }
    fn check_display_liquids(&self) -> bool {
        let s = &self.document["settings"];
        if s["aquifers_enabled"].as_bool() == Some(false) {
            return true;
        }
        // Only the vanilla fluid router qualifies for the dry-land shortcut.
        // Resolve references, so an overriding datapack cannot hide custom
        // floodedness behind a vanilla identifier.
        fn resolve<'a>(doc: &'a Value, mut v: &'a Value) -> Option<&'a Value> {
            for _ in 0..32 {
                match v.as_str() {
                    Some(name) => v = doc["density_functions"].get(name)?,
                    None => return Some(v),
                }
            }
            None
        }
        for (key, noise, scale, octave) in [
            ("barrier", "minecraft:aquifer_barrier", 0.5, -3),
            (
                "fluid_level_floodedness",
                "minecraft:aquifer_fluid_level_floodedness",
                0.67,
                -7,
            ),
            (
                "fluid_level_spread",
                "minecraft:aquifer_fluid_level_spread",
                0.7142857142857143,
                -5,
            ),
            ("lava", "minecraft:aquifer_lava", 1., -1),
        ] {
            let Some(v) = resolve(&self.document, &s["noise_router"][key]) else {
                return false;
            };
            if v["type"] != "minecraft:noise"
                || v["noise"] != noise
                || v["xz_scale"].as_f64() != Some(1.)
                || v["y_scale"].as_f64() != Some(scale)
            {
                return false;
            }
            let definition = &self.document["noises"][noise];
            if definition["firstOctave"].as_i64() != Some(octave)
                || definition["amplitudes"] != json!([1.])
            {
                return false;
            }
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn iceberg_prefix_matches_complete_columns_including_water_and_snow() {
        let mut doc = crate::backend::exterior_tests::document();
        doc["biome_source"]["biome"] = json!("minecraft:frozen_ocean");
        let world = World::new(303030, 0, doc).unwrap();
        let t = &world.terrain;
        let mut scratch = t.graph.raw_scratch().unwrap();
        let mut hits = 0;
        for i in 0..1024 {
            let (x, z) = (i * 173 - 9000, 10000 - i * 97);
            let mut job = t.job(x & !15, z & !15, false).unwrap();
            if let Some(row) = world.iceberg_record(x, z, &mut job, &mut scratch).unwrap() {
                let mut full = t.job(x & !15, z & !15, false).unwrap();
                let exact = world.generate_surface_point_depth(x, z, &mut full, false).unwrap();
                assert_eq!(row.values, exact.values, "iceberg {x} {z}");
                hits += 1;
                if hits == 24 {
                    break;
                }
            }
        }
        assert!(hits >= 8, "no meaningful ice coverage: {hits}");
    }

    #[test]
    fn iceberg_rejects_tied_climates() {
        let mut doc = crate::backend::exterior_tests::document();
        let entry = |name: &str| json!({"biome": name, "parameters": {
            "temperature":0, "humidity":0, "continentalness":0, "erosion":0,
            "depth":0, "weirdness":0, "offset":0
        }});
        doc["biome_source"] = json!({"type":"minecraft:multi_noise", "biomes":[
            entry("minecraft:frozen_ocean"), entry("minecraft:cold_ocean")
        ]});
        let world = World::new(303030, 0, doc).unwrap();
        let g = &world.terrain.graph;
        let mut scratch = g.raw_scratch().unwrap();
        assert!(world.source.unambiguous(g, [0, 15, 0], &mut scratch).is_none());
    }

    #[test]
    fn display_quadrants_keep_seams_and_skip_mixed_or_unrequested_cells() {
        let world = World::new(42, 0, crate::backend::exterior_tests::document()).unwrap();
        let points: Vec<_> = (0..64).map(|i| (i % 8 * 4, i / 8 * 4)).collect();
        let mut rows = [SurfaceColumn { values: [0; 10] }; 64];
        let mut known = 0;
        for i in 0..64 {
            let (x, z) = (i % 8, i / 8);
            if x == 0 || x == 7 || z == 0 || z == 7
                || ((x == 3 || x == 4) && (z == 3 || z == 4))
                || ((x == 2 || x == 5) && (z == 2 || z == 5))
            {
                rows[i].values = [80, 80, 0, DISPLAY, 1, 1, 1, 0, 0, 0];
                known |= 1u64 << i;
            }
        }
        rows[7].values[4] = 2;
        let mask = world.flat_interiors(&points, &mut rows, known, (1 << 9) | (1 << 14)).unwrap();
        assert_eq!(mask, known | (1 << 9));
        assert_eq!(rows[9].values, rows[0].values);
        assert_eq!(rows[7].values[4], 2);
        assert_eq!(rows[14].values, [0; 10]);
        assert_eq!(rows[10].values, [0; 10]);
    }


    #[test]
    fn visual_columns_ignore_exact_cache_warmup_and_eviction() {
        let root=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
        let read=|f:&str|serde_json::from_str::<Value>(&std::fs::read_to_string(root.join(f)).unwrap()).unwrap();
        let mut doc=read("overworld.json");
        for(k,f)in[("block_definitions","blocks.json"),("biomes","biomes.json"),
            ("grass_colormap","grass.json"),("foliage_colormap","foliage.json")] {doc[k]=read(f);}
        for seed in [0,42] {
            let cold=World::new(seed,seed,doc.clone()).unwrap();
            let warm=World::new(seed,seed,doc.clone()).unwrap();
            let points:Vec<_>=(0..16).map(|i|(100000+i/4,-100000+i%4)).collect();
            let expected=cold.display_points(&points).unwrap();
            warm.surface_points(&points).unwrap();
            assert_eq!(warm.display_points(&points).unwrap().iter().map(|r|r.values).collect::<Vec<_>>(),
                expected.iter().map(|r|r.values).collect::<Vec<_>>());
            cold.surface_points(&points).unwrap();
            cold.display_columns.lock().unwrap().clear();
            assert_eq!(cold.display_points(&points).unwrap().iter().map(|r|r.values).collect::<Vec<_>>(),
                expected.iter().map(|r|r.values).collect::<Vec<_>>());
        }
    }

    #[test]
    fn exact_page_matches_scalar_requests_in_reverse_order() {
        let root=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
        let read=|f:&str|serde_json::from_str::<Value>(&std::fs::read_to_string(root.join(f)).unwrap()).unwrap();
        let mut doc=read("overworld.json");
        for(k,f)in[("block_definitions","blocks.json"),("biomes","biomes.json"),
            ("grass_colormap","grass.json"),("foliage_colormap","foliage.json")] {doc[k]=read(f);}
        let batch=World::new(42,42,doc.clone()).unwrap();
        let scalar=World::new(42,42,doc).unwrap();
        let points:Vec<_>=(0..16).map(|i|(-20+i/4,-36+i%4)).collect();
        let rows=batch.surface_points(&points).unwrap();
        for(i,&(x,z))in points.iter().enumerate().rev() {
            assert_eq!(rows[i].values,scalar.surface_point(x,z).unwrap().values,"point={x},{z}");
        }
    }

    #[test]
    fn display_cache_overflow_preserves_other_columns_and_updates_do_not_duplicate_fifo() {
        let mut cache = DisplayColumns::new(65536);
        let value = SurfaceColumn { values: [7; 10] };
        for x in 0..65536 { cache.insert((x, -x), value); }
        for _ in 0..100 { cache.insert((10, -10), SurfaceColumn { values: [9; 10] }); }
        assert_eq!(cache.order.len(), 65536);
        cache.insert((65536, -65536), value);
        assert!(cache.get(&(0, 0)).is_none());
        assert_eq!(cache.values.len(), 65536);
        assert_eq!(cache.evictions, 1);
        assert_eq!(cache.get(&(10, -10)).unwrap().values, [9; 10]);
        assert!((1..65536).all(|x| cache.contains_key(&(x, -x))));
        cache.clear();
        assert!(cache.values.is_empty() && cache.order.is_empty());
        cache.insert((-1, 1), value);
        assert_eq!(cache.get(&(-1, 1)).unwrap().values, [7; 10]);
    }

    #[test]
    fn gpu_floor_guesses_never_skip_higher_layers_or_change_cached_rows() {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
        let read = |f: &str| serde_json::from_str::<Value>(&std::fs::read_to_string(root.join(f)).unwrap()).unwrap();
        let mut doc = read("overworld.json");
        for (k, f) in [("block_definitions","blocks.json"),("biomes","biomes.json"),
                       ("grass_colormap","grass.json"),("foliage_colormap","foliage.json")] { doc[k] = read(f); }
        let w = World::new(42, 42, doc.clone()).unwrap();
        let cpu = World::new(42, 42, doc).unwrap();
        let points: Vec<_> = (0..64).map(|i| ((i-32)*128,(i%11-5)*256)).collect();
        let mut hints = Vec::new();
        for &(x,z) in &points {
            let mut job = w.terrain.job(x,z,false).unwrap();
            job.display = true;
            let y = job.density_surface(x,z);
            let h = y.map_or(-64, |v| v+1);
            for guess in [h,h-1,h+1,h-8,h+8,320,-64,i32::MIN] {
                let mut check = w.terrain.job(x,z,false).unwrap();
                check.display = true;
                assert_eq!(check.density_surface_guided(x,z,Some(guess)),y,"{x}/{z} {guess}");
            }
            hints.push(if x == 0 {i32::MIN} else {h + (x/128)%4});
        }
        assert!(w.display_with_heights(&points, &[0]).is_err());
        assert!(w.display_with_heights(&points, &[321;64]).is_err());
        let expected = cpu.display_points(&points).unwrap();
        for rows in [w.display_with_heights(&points,&hints).unwrap(), w.display_points(&points).unwrap()] {
            for (a,b) in rows.iter().zip(&expected) { assert_eq!(a.values,b.values); }
        }
    }

    #[test]
    fn raw_biome_workspace_matches_full_workspace_for_display_and_fallback_records() {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
        let read = |f: &str| serde_json::from_str::<Value>(&std::fs::read_to_string(root.join(f)).unwrap()).unwrap();
        let mut doc = read("overworld.json");
        for (k, f) in [("block_definitions","blocks.json"),("biomes","biomes.json"),
                       ("grass_colormap","grass.json"),("foliage_colormap","foliage.json")] { doc[k] = read(f); }
        for seed in [0, 731] {
            let w = World::new(seed, seed, doc.clone()).unwrap();
            let t = &w.terrain;
            let mut raw = t.graph.raw_scratch().unwrap();
            for (x,z) in [(-17,31),(0,0),(1537,-2049),(100_000,-100_000)] {
                let mut full = t.graph.scratch(x & !15,z & !15,t.cell_width,t.cell_height).unwrap();
                let mut a = t.job(x & !15,z & !15,false).unwrap();
                let mut b = t.job(x & !15,z & !15,false).unwrap();
                a.display = w.display_liquids_supported(); b.display = a.display;
                let expected = w.display_record(x,z,&mut a,&mut full).unwrap();
                let actual = w.display_record(x,z,&mut b,&mut raw).unwrap();
                assert_eq!(actual.map(|v|v.values),expected.map(|v|v.values),"seed={seed},point={x},{z}");
                // The exact exterior fallback uses this same workspace only for biomes.
                a.display=false; b.display=false;
                let expected=w.exterior_record(x,z,&mut a,&mut full).unwrap();
                let actual=w.exterior_record(x,z,&mut b,&mut raw).unwrap();
                assert_eq!(actual.map(|v|v.values),expected.map(|v|v.values));
            }
        }
    }

    #[test]
    fn resolved_color_biome_matches_an_independent_lookup_for_dry_and_liquid_columns() {
        let root=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
        let read=|name:&str|serde_json::from_str::<Value>(&std::fs::read_to_string(root.join(name)).unwrap()).unwrap();
        let mut doc=read("overworld.json");
        for(k,f)in[("block_definitions","blocks.json"),("biomes","biomes.json"),("grass_colormap","grass.json"),("foliage_colormap","foliage.json")]{doc[k]=read(f);}
        let world=World::new(0,0,doc).unwrap();let mut dry=0;let mut liquid=0;
        let mut scratch=world.terrain.graph.raw_scratch().unwrap();
        for i in 0..256 {
            let(x,z)=(100000+i%16*64,100000+i/16*64);
            let mut job=world.terrain.job(x,z,false).unwrap();job.display=true;
            if let Some(row)=world.display_record(x,z,&mut job,&mut scratch).unwrap() {
                let v=row.values;let expected=world.record_surface(x,z,v[0],v[1],v[2],[v[4]as u32,v[5]as u32,v[6]as u32],&mut scratch,&mut None).unwrap();
                assert_eq!(row.values,expected.values,"point={x},{z}");
                if v[2]==0 {dry+=1;}else{liquid+=1;}
            }
        }
        assert!(dry>0 && liquid>0,"dry={dry},liquid={liquid}");
    }

    #[test]
    fn vanilla_fluid_router_enables_display_sampling() {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
        let read = |f: &str| {
            serde_json::from_str::<Value>(&std::fs::read_to_string(root.join(f)).unwrap()).unwrap()
        };
        let mut d = read("overworld.json");
        for (k, f) in [
            ("block_definitions", "blocks.json"),
            ("biomes", "biomes.json"),
            ("grass_colormap", "grass.json"),
            ("foliage_colormap", "foliage.json"),
        ] {
            d[k] = read(f);
        }
        let w = World::new(0, 0, d).unwrap();
        assert!(w.display_liquids_supported());
        assert!(w
            .surface
            .display_safe_for_biome(&w.palette, Some("minecraft:plains")));
        let mut job = w.terrain.job(100000, 100000, false).unwrap();
        assert!(!w.terrain.graph.requires_complete_column_order());
        let h = job.preliminary(100000, 100000);
        let mut scratch = w
            .terrain
            .graph
            .scratch(100000, 100000, w.terrain.cell_width, w.terrain.cell_height)
            .unwrap();
        job.display = true;
        let row = w
            .exterior_record(100000, 100000, &mut job, &mut scratch)
            .unwrap();
        assert!(
            row.is_some(),
            "ordinary surface rules must support display records, preliminary={h}"
        );
    }
}

#[cfg(test)]
#[path = "mod_admission_tests.rs"]
mod mod_admission_tests;
