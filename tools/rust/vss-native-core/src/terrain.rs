//! Vanilla NoiseBasedChunkGenerator base columns, Aquifer and OreVeinifier.
//! No structure starts, carvers or decoration are implied by a base column.
use crate::{
    density::{clamped_lerp, integer, string, Graph, Id, Mode, Result, Scratch},
    random::Positional,
};
use serde_json::Value;
mod top_cache;
mod dry_air;
mod dense_chunk;
mod exterior_region;
mod aquifer_nearby;
pub(crate) use top_cache::TopCache;
// Job-local coordinates/IDs are lookup keys, never an evaluation order.
use rustc_hash::{FxHashMap as HashMap, FxHashSet};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
#[repr(u8)]
pub enum Substance {
    Air,
    Default,
    Water,
    Lava,
    CopperOre,
    RawCopper,
    Granite,
    IronOre,
    RawIron,
    Tuff,
}
impl Substance {
    pub fn block_name(self, default: &str) -> &str {
        match self {
            Self::Air => "minecraft:air",
            Self::Default => default,
            Self::Water => "minecraft:water",
            Self::Lava => "minecraft:lava",
            Self::CopperOre => "minecraft:copper_ore",
            Self::RawCopper => "minecraft:raw_copper_block",
            Self::Granite => "minecraft:granite",
            Self::IronOre => "minecraft:deepslate_iron_ore",
            Self::RawIron => "minecraft:raw_iron_block",
            Self::Tuff => "minecraft:tuff",
        }
    }
    pub fn fluid(self) -> bool {
        matches!(self, Self::Water | Self::Lava)
    }
    pub fn solid(self) -> bool {
        self != Self::Air && !self.fluid()
    }
}
#[derive(Clone, Copy)]
struct Fluid {
    level: i32,
    kind: Substance,
}
impl Fluid {
    fn at(self, y: i32) -> Substance {
        if y < self.level {
            self.kind
        } else {
            Substance::Air
        }
    }
}
pub struct Terrain {
    ftf: Option<std::sync::Arc<crate::freeterraforged_cells::Cells>>,
    sky: Option<crate::density::sky::Sky>,
    pub graph: Graph,
    pub min_y: i32,
    pub height: i32,
    pub sea_level: i32,
    pub cell_width: i32,
    pub cell_height: i32,
    pub default_block: String,
    fluid: Substance,
    aquifers: bool,
    ores: bool,
    reuse_dry_air: bool,
    reuse_aquifer_nearby: bool,
    final_density: Id,
    initial: Id,
    barrier: Id,
    floodedness: Id,
    spread: Id,
    lava: Id,
    erosion: Id,
    depth: Id,
    vein_toggle: Id,
    vein_ridged: Id,
    vein_gap: Id,
    aquifer_random: Positional,
    ore_random: Positional,
}
#[derive(Clone)]
pub struct Column {
    pub min_y: i32,
    pub blocks: Vec<Substance>,
    pub surface_height: i32,
    pub ocean_floor: i32,
    pub fluid_height: Option<i32>,
}
pub struct Job<'a> {
    pub terrain: &'a Terrain,
    pub scratch: Scratch,
    pub beard: Option<&'a crate::beard::Beard>,
    pub(crate) display: bool,
    pub(crate) reuse_density_cells: bool,
    density_cells: HashMap<[i32; 3], bool>,
    density_ceiling: HashMap<(i32, i32), i32>,
    density_height: Option<((i32, i32), Option<i32>)>,
    display_tops: HashMap<(i32, i32), Option<(i32, Substance)>>,
    levels: HashMap<(i32, i32), i32>,
    nearby: aquifer_nearby::Nearby,
    locations: HashMap<[i32; 3], [i32; 3]>,
    fluids: HashMap<[i32; 3], Fluid>,
    // Per-job lower limit of contiguous, whole-cell certified sky.
    clear_sky: [Option<(i32, i32, i32)>; 16],
    proven_air_cells: HashMap<[i32; 3], bool>,
    surface_columns: HashMap<(i32, i32), Column>,
    surface_bottoms: HashMap<(i32, i32), (i32, i32)>,
    surface_tops: HashMap<(i32, i32), Option<(i32, Substance)>>,
    /// Results of `surface_top`, keyed the same way. Kept separate from
    /// `surface_tops` on purpose: that map uses `None` as a "not found yet"
    /// sentinel while `prepare_surface_columns_inner` is filling it, so writing
    /// real tops into it would make that pass stop early and change its output.
    neighbour_tops: HashMap<(i32, i32), Option<(i32, Substance)>>,
    /// Optional cache shared across columns, owned by `World`.
    ///
    /// `neighbour_tops` alone cannot serve a sparse query: `Job` is built per
    /// column, and the four neighbour positions inside one column are all
    /// distinct, so the map never sees a repeat. It only pays off when one
    /// `Job` handles many columns. A `World`-owned map survives across calls,
    /// which is what makes neighbouring grid samples reuse each other's scans.
    ///
    /// A top is a pure function of `(x, z)` given the world's fixed
    /// `adjustments`, so sharing it across columns cannot change any result.
    pub(crate) shared_tops: Option<&'a std::sync::Mutex<TopCache>>,
}
/// Owned query context, parked only within its immutable World and chunk.
/// No borrowed terrain or structure pointers cross a call boundary.
pub(crate) struct SurfaceWork {
    scratch: Scratch,
    density_cells: HashMap<[i32; 3], bool>,
    density_ceiling: HashMap<(i32, i32), i32>,
    density_height: Option<((i32, i32), Option<i32>)>,
    display_tops: HashMap<(i32, i32), Option<(i32, Substance)>>,
    levels: HashMap<(i32, i32), i32>,
    locations: HashMap<[i32; 3], [i32; 3]>,
    fluids: HashMap<[i32; 3], Fluid>,
    proven_air_cells: HashMap<[i32; 3], bool>,
    tops: HashMap<(i32, i32), Option<(i32, Substance)>>,
}
impl SurfaceWork {
    pub(crate) fn retained_bytes(&self) -> usize {
        self.scratch.retained_bytes()
            + self.density_cells.capacity()*64
            + self.density_ceiling.capacity()*64
            + (self.levels.capacity()+self.locations.capacity()+self.fluids.capacity()+self.tops.capacity()+self.proven_air_cells.capacity()+self.display_tops.capacity())*64
    }
}
const WAY_BELOW_MIN_Y: i32 = -32512;
impl Terrain {
    fn global_fluid(&self, y: i32, lava: i32) -> Fluid {
        if y < lava.min(self.sea_level) {
            Fluid { level: lava, kind: Substance::Lava }
        } else {
            Fluid { level: self.sea_level, kind: self.fluid }
        }
    }

    /// Preview-only exterior search. Raw density bypasses interpolation arrays,
    /// aquifers, ores and structure blending; exact columns never call this.
    pub fn preview_height(&self, x: i32, z: i32, scratch: &mut Scratch) -> i32 {
        let correction = self.graph.preview_correction(self.final_density);
        let top = self.min_y + self.height - 1;
        let mut air = top + 1;
        let mut y = top;
        loop {
            if self.graph.raw_positive(self.final_density, [x, y, z], scratch, correction) {
                let mut solid = y;
                while air - solid > 4 {
                    let middle = solid + (air - solid) / 2;
                    if self.graph.raw_positive(self.final_density, [x, middle, z], scratch, correction) {
                        solid = middle;
                    } else {
                        air = middle;
                    }
                }
                return solid + 1;
            }
            if y == self.min_y { return self.min_y; }
            air = y;
            y = (y - 16).max(self.min_y);
        }
    }

    /// Only use the initial density as a surface estimate for recognized
    /// overworld graphs with order-independent sampling.
    pub(crate) fn supports_guided_preview(&self) -> bool {
        if self.sky.is_none() || self.ftf.is_some() || self.fluid != Substance::Water
            || !self.graph.can_defer_display_slope()
        {
            return false;
        }
        let (min, max) = self.graph.global_range(self.initial);
        // Global bounds include rounding padding even for constants.
        !self.graph.raw_y_independent(self.initial) && min <= 0. && max > 0.
    }

    /// CPU preview and GPU fallback share the initial-density estimate,
    /// eight-block march and one-block refinement.
    pub(crate) fn guided_preview_height(&self, x: i32, z: i32, s: &mut Scratch) -> i32 {
        let bottom = self.min_y;
        let top = bottom + self.height - 1;
        let mut lo = bottom;
        let mut hi = top + 1;
        while hi - lo > 1 {
            let mid = lo + (hi - lo) / 2;
            if self.graph.compute(self.initial, [x, mid, z], Mode::Raw, s) > 0.0 {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        let correction = self.graph.preview_correction(self.final_density);
        // Near the estimated floor the upper bound rarely proves air.
        // Evaluate the density once instead of redoing the same noise work.
        let mut solid = |y| {
            if y <= lo + 8 {
                self.graph.compute(self.final_density, [x, y, z], Mode::Raw, s) > 0.
            } else {
                self.graph.raw_positive(self.final_density, [x, y, z], s, correction)
            }
        };
        'march: for (start, stop) in [((lo + 40).min(top), (lo - 40).max(bottom)), (top, bottom)] {
            let mut y = start;
            if solid(y) {
                while y < top && solid((y + 8).min(top)) {
                    y = (y + 8).min(top);
                }
                if y == top { return top + 1; }
            } else {
                loop {
                    if y - 8 < stop { continue 'march; }
                    y -= 8;
                    if solid(y) { break; }
                }
            }
            let mut air = (y + 8).min(top);
            while air - y > 1 {
                let mid = y + (air - y) / 2;
                if solid(mid) { y = mid; } else { air = mid; }
            }
            return air;
        }
        bottom
    }

    pub fn preview_fluid(&self, floor: i32) -> (i32, i32) {
        // Empty End columns must stay empty. This deliberately omits aquifers.
        if floor == self.min_y || floor >= self.sea_level { return (floor, 0); }
        match self.fluid {
            Substance::Water => (self.sea_level, 1),
            Substance::Lava => (self.sea_level, 2),
            _ => (floor, 0),
        }
    }

    pub fn from_document(seed: i64, doc: &Value) -> Result<Self> {
        Self::with_cells(seed, doc, None)
    }
    pub(crate) fn with_cells(seed: i64, doc: &Value,
        cells: Option<std::sync::Arc<crate::freeterraforged_cells::Cells>>) -> Result<Self> {
        let graph = Graph::with_cells(seed, doc, cells.clone())?;
        let s = &doc["settings"];
        let n = &s["noise"];
        let min_y = integer(n, "min_y")?;
        let height = integer(n, "height")?;
        let cell_width = integer(n, "size_horizontal")?
            .checked_mul(4)
            .ok_or("cell width overflow")?;
        let cell_height = integer(n, "size_vertical")?
            .checked_mul(4)
            .ok_or("cell height overflow")?;
        if !(4..=64).contains(&cell_width)
            || !(4..=64).contains(&cell_height)
            || height <= 0
            || height > 4096
            || min_y < -4096
            || min_y + height > 4096
            || height % cell_height != 0
            || min_y % cell_height != 0
        {
            return Err("unsupported noise dimensions".into());
        }
        let fluid = match string(&s["default_fluid"], "Name")? {
            "minecraft:water" => Substance::Water,
            "minecraft:lava" => Substance::Lava,
            "minecraft:air" => Substance::Air,
            n => return Err(format!("unsupported default fluid {n}")),
        };
        Ok(Self {
            min_y,
            height,
            ftf: cells,
            sky: graph.compile_sky(cell_width, cell_height),
            cell_width,
            cell_height,
            sea_level: integer(s, "sea_level")?,
            default_block: string(&s["default_block"], "Name")?.into(),
            fluid,
            aquifers: s["aquifers_enabled"]
                .as_bool()
                .ok_or("missing aquifer flag")?,
            ores: s["ore_veins_enabled"].as_bool().ok_or("missing ore flag")?,
            final_density: graph.root("final_density")?,
            initial: graph.root("initial_density_without_jaggedness")?,
            barrier: graph.root("barrier")?,
            floodedness: graph.root("fluid_level_floodedness")?,
            spread: graph.root("fluid_level_spread")?,
            lava: graph.root("lava")?,
            erosion: graph.root("erosion")?,
            depth: graph.root("depth")?,
            vein_toggle: graph.root("vein_toggle")?,
            vein_ridged: graph.root("vein_ridged")?,
            vein_gap: graph.root("vein_gap")?,
            reuse_dry_air: doc["vss_dry_air"].as_bool() != Some(false),
            reuse_aquifer_nearby: doc["vss_aquifer_nearby"].as_bool() != Some(false),
            aquifer_random: graph.random.from_hash("minecraft:aquifer").positional(),
            ore_random: graph.random.from_hash("minecraft:ore").positional(),
            graph,
        })
    }
    pub fn job(&self, x: i32, z: i32, base_column: bool) -> Result<Job<'_>> {
        if !(-30_000_000..=30_000_000).contains(&x) || !(-30_000_000..=30_000_000).contains(&z) {
            return Err("outside supported world coordinates".into());
        }
        let width = if base_column { self.cell_width } else { 16 };
        let x = x.div_euclid(width) * width;
        let z = z.div_euclid(width) * width;
        let mut scratch = self
            .graph
            .scratch(x & !3, z & !3, self.cell_width, self.cell_height)?;
        scratch.span = width & !3;
        // Exposed stateful caches retain the original initialization order.
        // Caches sheltered by Flat are filled lazily at its fixed height.
        self.graph.initialize_column_caches(&mut scratch);
        Ok(Job {
            terrain: self,
            scratch,
            beard: None,
            display: false,
            reuse_density_cells: false,
            density_cells: HashMap::default(),
            density_ceiling: HashMap::default(),
            density_height: None,
            display_tops: HashMap::default(),
            levels: HashMap::default(),
            nearby: aquifer_nearby::Nearby::default(),
            locations: HashMap::default(),
            fluids: HashMap::default(),
            clear_sky: [None; 16],
            proven_air_cells: HashMap::default(),
            surface_columns: HashMap::default(),
            surface_bottoms: HashMap::default(),
            surface_tops: HashMap::default(),
            neighbour_tops: HashMap::default(),
            shared_tops: None,
        })
    }
    pub fn base_column(&self, x: i32, z: i32) -> Result<Column> {
        self.job(x, z, true)?.column(x, z)
    }
    /// Exact air proof for a coarse exterior cell. Stateful graphs keep their
    /// full descending columns, including ore evaluation and fresh cache scope.
    pub fn exterior_footprint(&self, x: i32, z: i32, step: i32, bottom: i32, top: i32) -> Result<Option<Vec<u8>>> {
        if ![1, 2, 4].contains(&step) || bottom < self.min_y || top > self.min_y + self.height || bottom >= top
            || x < -30_000_000 || z < -30_000_000 || x > 30_000_000 - step || z > 30_000_000 - step {
            return Err("exterior footprint bounds".into());
        }
        let ordered = self.graph.requires_complete_column_order();
        let mut occupied = vec![0; (top - bottom) as usize];
        let mut missing = occupied.len();
        let mut job = None;
        let mut scope = None;
        for dz in 0..step { for dx in 0..step {
            let (xx, zz) = (x + dx, z + dz);
            if ordered {
                let column = self.base_column(xx, zz)?;
                if dx == 0 && dz == 0 && column.blocks[(top - 1 - self.min_y) as usize] == Substance::Air {
                    return Ok(None);
                }
                for y in bottom..top {
                    let i = (y - bottom) as usize;
                    if occupied[i] == 0 && column.blocks[(y - self.min_y) as usize] != Substance::Air {
                        occupied[i] = 1; missing -= 1;
                    }
                }
            } else {
                let cell = (xx.div_euclid(self.cell_width), zz.div_euclid(self.cell_width));
                if scope != Some(cell) {
                    job = Some(self.job(xx, zz, true)?);
                    scope = Some(cell);
                }
                let job = job.as_mut().unwrap();
                for y in (bottom..top).rev() {
                    let i = (y - bottom) as usize;
                    // One solid block proves this height in the union forever.
                    if occupied[i] != 0 { continue; }
                    let solid = job.base_substance([xx, y, zz]) != Substance::Air;
                    if dx == 0 && dz == 0 && y == top - 1 && !solid { return Ok(None); }
                    if solid { occupied[i] = 1; missing -= 1; }
                }
            }
            if missing == 0 { return Ok(Some(occupied)); }
        }}
        Ok(Some(occupied))
    }

    /// Work remains local to one bounded batch; no proof survives the caller.
    pub fn exterior_footprints(&self, requests: &[(i32, i32, i32, i32, i32)]) -> Result<Option<Vec<Option<Vec<u8>>>>> {
        let _scope = crate::prof::Scope::new(&crate::prof::FOOTPRINT);
        if requests.len() > 8 { return Err("exterior batch size".into()); }
        if self.graph.requires_complete_column_order() {
            return Ok(None);
        }
        let mut cells = FxHashSet::default();
        let width = self.cell_width.max(16);
        let mut scopes = FxHashSet::default();
        let mut overlap = false;
        let mut scope_overlap = false;
        for &(x, z, step, bottom, top) in requests {
            if ![1, 2, 4].contains(&step) || bottom < self.min_y || top > self.min_y + self.height || bottom >= top
                || x < -30_000_000 || z < -30_000_000 || x > 30_000_000 - step || z > 30_000_000 - step {
                return Err("exterior batch bounds".into());
            }
            let mut request_cells = FxHashSet::default();
            let mut request_scopes = FxHashSet::default();
            for dz in 0..step { for dx in 0..step {
                let cell = ((x + dx).div_euclid(self.cell_width), (z + dz).div_euclid(self.cell_width));
                let scope = ((x + dx).div_euclid(width), (z + dz).div_euclid(width));
                if request_cells.insert(cell) && !cells.insert(cell) { overlap = true; }
                if request_scopes.insert(scope) && !scopes.insert(scope) { scope_overlap = true; }
                if scopes.len() > 8 { return Ok(None); }
            }}
        }
        let chunk_scope = self.graph.has_stateful_queries() || cells.len() > 8 || !overlap;
        if chunk_scope && !scope_overlap { return Ok(None); }
        if chunk_scope && self.cell_width < 16 && 16 % self.cell_width != 0 { return Ok(None); }
        // Sheltered Flat caches and adjacent noise cells can share one covered
        // chunk lattice. Exposed stateful graphs retain their scalar ordering.
        let width = if chunk_scope { width } else { self.cell_width };
        let mut jobs = HashMap::default();
        let mut results = Vec::with_capacity(requests.len());
        for &(x, z, step, bottom, top) in requests {
            let mut occupied = vec![0; (top - bottom) as usize];
            let mut missing = occupied.len();
            let mut rejected = false;
            for dz in 0..step { for dx in 0..step {
                let (xx, zz) = (x + dx, z + dz);
                let cell = (xx.div_euclid(width), zz.div_euclid(width));
                if !jobs.contains_key(&cell) {
                    jobs.insert(cell, self.job(xx, zz, !chunk_scope || self.cell_width >= 16)?);
                }
                let job = jobs.get_mut(&cell).unwrap();
                for y in (bottom..top).rev() {
                    let index = (y - bottom) as usize;
                    if occupied[index] != 0 { continue; }
                    let solid = job.base_substance([xx, y, zz]) != Substance::Air;
                    if dx == 0 && dz == 0 && y == top - 1 && !solid { rejected = true; break; }
                    if solid { occupied[index] = 1; missing -= 1; }
                }
                if rejected || missing == 0 { break; }
            }
                if rejected || missing == 0 { break; }
            }
            results.push(if rejected { None } else { Some(occupied) });
        }
        Ok(Some(results))
    }
}
impl Job<'_> {
    fn global(&mut self, p: [i32; 3]) -> Fluid {
        let t = self.terrain;
        let lava = t.ftf.as_ref().map_or(-54, |cells| cells.lava_level(&mut self.scratch.ftf, p, t.sea_level));
        t.global_fluid(p[1], lava)
    }

    /// Batch-local sparse display reuse. Exact and order-sensitive routes keep
    /// their normal jobs. Never carry a sampled height/proof into another chunk.
    pub(crate) fn reset_display_chunk(&mut self, x: i32, z: i32) -> Result<()> {
        if !(-30_000_000..=30_000_000).contains(&x) || !(-30_000_000..=30_000_000).contains(&z) {
            return Err("outside supported world coordinates".into());
        }
        self.scratch.reset_chunk(x & !15, z & !15);
        self.terrain.graph.initialize_column_caches(&mut self.scratch);
        self.beard = None;
        self.display = false;
        self.reuse_density_cells = false;
        self.density_cells.clear();
        self.density_ceiling.clear();
        self.density_height = None;
        self.display_tops.clear();
        self.levels.clear();
        self.nearby = aquifer_nearby::Nearby::default();
        self.locations.clear();
        self.fluids.clear();
        self.clear_sky.fill(None);
        self.proven_air_cells.clear();
        self.surface_columns.clear();
        self.surface_bottoms.clear();
        self.surface_tops.clear();
        self.neighbour_tops.clear();
        self.shared_tops = None;
        Ok(())
    }

    pub(crate) fn park(mut self) -> SurfaceWork {
        self.scratch.release_shared_corners();
        SurfaceWork { scratch: self.scratch, density_cells: self.density_cells, density_ceiling: self.density_ceiling,
            density_height: self.density_height,
            display_tops: self.display_tops, levels: self.levels,
            locations: self.locations, fluids: self.fluids, tops: self.neighbour_tops,
            proven_air_cells: self.proven_air_cells }
    }

    /// Sparse surface requests share NoiseChunk cells too. Visit each needed
    /// cell once, retaining complete centre columns and only the first block
    /// of steepness neighbours. This is also the full-depth fallback.
    pub fn prepare_surface_columns(&mut self, centres: &[(i32, i32)]) {
        self.prepare_surface_columns_inner(centres, |_, _, _| None, false);
    }

    pub fn surface_bottom(&self, x: i32, z: i32) -> Option<(i32, i32)> {
        self.surface_bottoms.get(&(x, z)).copied()
    }

    pub fn prepare_surface_columns_with_depth(
        &mut self,
        centres: &[(i32, i32)],
        padding: impl FnMut(i32, i32, i32) -> Option<i32>,
    ) {
        self.prepare_surface_columns_inner(centres, padding, true);
    }

    fn prepare_surface_columns_inner(
        &mut self,
        centres: &[(i32, i32)],
        mut padding: impl FnMut(i32, i32, i32) -> Option<i32>,
        exterior: bool,
    ) {
        let t = self.terrain;
        if !t.graph.requires_complete_column_order() || centres.is_empty() {
            return;
        }
        self.surface_columns.clear();
        self.surface_bottoms.clear();
        self.surface_tops.clear();
        let mut needed = std::collections::BTreeMap::new();
        for &(x, z) in centres {
            let x0 = x & !15;
            let z0 = z & !15;
            for p in [
                (x, z),
                (x, (z - 1).max(z0)),
                (x, (z + 1).min(z0 + 15)),
                ((x - 1).max(x0), z),
                ((x + 1).min(x0 + 15), z),
            ] {
                needed.entry(p).or_insert(false);
            }
            needed.insert((x, z), true);
        }
        if exterior {
            t.graph.plan_surface_slices(
                &mut self.scratch,
                &needed.keys().copied().collect::<Vec<_>>(),
            );
        } else {
            self.scratch.clear_surface_slices();
        }
        let mut cells = std::collections::BTreeMap::<_, Vec<_>>::new();
        for ((x, z), full) in needed {
            cells
                .entry((x.div_euclid(t.cell_width), z.div_euclid(t.cell_width)))
                .or_default()
                .push((x, z, full));
            self.surface_tops.insert((x, z), None);
            if full {
                self.surface_columns.insert(
                    (x, z),
                    Column {
                        min_y: t.min_y,
                        blocks: vec![Substance::Air; t.height as usize],
                        surface_height: t.min_y,
                        ocean_floor: t.min_y,
                        fluid_height: None,
                    },
                );
            }
        }
        for columns in cells.values() {
            for cy in (t.min_y..t.min_y + t.height)
                .step_by(t.cell_height as usize)
                .rev()
            {
                if columns.iter().all(|&(x, z, full)| {
                    (!full && self.surface_tops[&(x, z)].is_some())
                        || self
                            .surface_bottoms
                            .get(&(x, z))
                            .is_some_and(|&(bottom, _)| cy + t.cell_height <= bottom)
                }) {
                    break;
                }
                for y in (cy..cy + t.cell_height).rev() {
                    for &(x, z, full) in columns {
                        if !full && self.surface_tops[&(x, z)].is_some() {
                            continue;
                        }
                        if self
                            .surface_bottoms
                            .get(&(x, z))
                            .is_some_and(|&(bottom, _)| y < bottom)
                        {
                            continue;
                        }
                        let block = self.block([x, y, z]);
                        if block != Substance::Air && self.surface_tops[&(x, z)].is_none() {
                            self.surface_tops.insert((x, z), Some((y, block)));
                        }
                        if let Some(column) = self.surface_columns.get_mut(&(x, z)) {
                            if block.solid() && column.ocean_floor == t.min_y {
                                let top = self.surface_tops[&(x, z)].map_or(y + 1, |(y, _)| y + 1);
                                if let Some(extra) = padding(x, top, z) {
                                    let bottom = (y - 7 - extra).max(t.min_y);
                                    if bottom > t.min_y {
                                        self.surface_bottoms.insert((x, z), (bottom, extra));
                                    }
                                }
                            }
                            column.blocks[(y - t.min_y) as usize] = block;
                            if block != Substance::Air {
                                column.surface_height = column.surface_height.max(y + 1);
                            }
                            if block.solid() {
                                column.ocean_floor = column.ocean_floor.max(y + 1);
                            }
                            if block.fluid() && column.fluid_height.is_none() {
                                column.fluid_height = Some(y + 1);
                            }
                        }
                    }
                }
            }
        }
    }

    /// Visit a chunk in NoiseChunk's cell order. A column-at-a-time reader
    /// revisits each 4x4 horizontal cell sixteen times on stateful graphs.
    pub fn fill_chunk(
        &mut self,
        x0: i32,
        z0: i32,
        mut write: impl FnMut(i32, i32, i32, Substance),
    ) {
        let t = self.terrain;
        if self.fill_dense_chunk(x0, z0, &mut write) {
            return;
        }
        if t.graph.requires_complete_column_order() {
            let first_x = x0.div_euclid(t.cell_width) * t.cell_width;
            let first_z = z0.div_euclid(t.cell_width) * t.cell_width;
            for cx in (first_x..x0 + 16).step_by(t.cell_width as usize) {
                for cz in (first_z..z0 + 16).step_by(t.cell_width as usize) {
                    for cy in (t.min_y..t.min_y + t.height)
                        .step_by(t.cell_height as usize)
                        .rev()
                    {
                        for y in (cy..cy + t.cell_height).rev() {
                            for x in cx.max(x0)..(cx + t.cell_width).min(x0 + 16) {
                                for z in cz.max(z0)..(cz + t.cell_width).min(z0 + 16) {
                                    write(x, y, z, self.block([x, y, z]));
                                }
                            }
                        }
                    }
                }
            }
        } else {
            for x in x0..x0 + 16 {
                for z in z0..z0 + 16 {
                    for y in (t.min_y..t.min_y + t.height).rev() {
                        write(x, y, z, self.block([x, y, z]));
                    }
                }
            }
        }
    }

    fn compute(&mut self, id: Id, p: [i32; 3], mode: Mode) -> f64 {
        self.terrain.graph.compute(id, p, mode, &mut self.scratch)
    }
    /// Benchmark/diagnostic hook: the initial-density node the preliminary
    /// height march evaluates.  Read-only, no behaviour change.
    pub fn initial_density_id(&self) -> Id {
        self.terrain.initial
    }

    /// Diagnostic only, never called by generation. A coarse top-down march
    /// using the exact `Job::block` predicate that `surface_top` uses, stepping
    /// 16 blocks and then scanning the stride it landed in.
    ///
    /// The probe predicate and the target predicate have to be the same one.
    /// `Terrain::preview_height` fails as a pre-scan not because it is coarse
    /// but because it asks `final_density > 0`, while `surface_top` asks
    /// whether `substance` reports air - and the aquifer and global fluid layer
    /// make those two disagree by tens of blocks over deep water.
    ///
    /// Bisection is deliberately not used: `block != Air` is not monotone in y,
    /// because an isolated thin layer (snow, a water surface, a structure
    /// remnant) can sit alone between air on both sides. Scanning the landed
    /// stride costs up to 15 extra block calls and makes the answer exact.
    ///
    /// Returns floor semantics, matching `Job::surface_top`.
    pub fn probe_height_by_block(&mut self, x: i32, z: i32) -> i32 {
        let t = self.terrain;
        let top = t.min_y + t.height - 1;
        let mut y = top;
        loop {
            if self.block([x, y, z]) != Substance::Air {
                // Everything above `y` was sampled and was air, so the answer
                // is the highest non-air in (y, y + 15].
                let mut probe = (y + 15).min(top);
                while probe > y {
                    if self.block([x, probe, z]) != Substance::Air {
                        return probe + 1;
                    }
                    probe -= 1;
                }
                return y + 1;
            }
            if y == t.min_y {
                return t.min_y;
            }
            y = (y - 16).max(t.min_y);
        }
    }

    pub fn preliminary(&mut self, x: i32, z: i32) -> i32 {
        crate::prof::hit(&crate::prof::SURFACE.preliminary_calls);
        let key = (x & !3, z & !3);
        if let Some(&h) = self.levels.get(&key) {
            return h;
        }
        let mut h = i32::MAX;
        let t = self.terrain;
        if !t.graph.has_stateful_queries() || t.graph.has_initial_height_plan() {
            h=t.graph.first_above(t.initial,key.0,key.1,t.min_y,t.min_y+t.height,t.cell_height,0.390625,&mut self.scratch).unwrap_or(i32::MAX);
            if self.levels.len()<16384 {self.levels.insert(key,h);}
            return h;
        }
        let mut y = t.min_y + t.height;
        while y >= t.min_y {
            if self.compute(t.initial, [key.0, y, key.1], Mode::Single) > 0.390625 {
                h = y;
                break;
            }
            y -= t.cell_height;
        }
        if self.levels.len() < 16384 {
            self.levels.insert(key, h);
        }
        h
    }
    /// Exact base material for interior consumers. Leave custom fluids,
    /// ore veins, structure adjustments and general density graphs untouched.
    pub(crate) fn interior_base(&mut self, x: i32, z: i32) -> Result<(i32, Vec<Substance>)> {
        let t = self.terrain;
        if !t.aquifers && !t.ores && t.ftf.is_none() && self.beard.is_none() && self.scratch.beard == 0. {
            let mut top = t.min_y;
            let mut blocks = vec![Substance::Air; t.height as usize];
            if t.graph.interior_density(
                t.final_density, x, z, t.min_y, t.height, &mut self.scratch,
                |y, solid| {
                    let block = if solid { Substance::Default } else { t.global_fluid(y, -54).at(y) };
                    blocks[(y - t.min_y) as usize] = block;
                    if block != Substance::Air { top = top.max(y + 1); }
                },
            ) {
                return Ok((top, blocks));
            }
        }
        let column = self.column(x, z)?;
        Ok((column.surface_height, column.blocks))
    }

    pub fn column(&mut self, x: i32, z: i32) -> Result<Column> {
        self.column_view(x, z).map(std::borrow::Cow::into_owned)
    }

    /// Read-only surface consumers can borrow a prepared column until the next job mutation.
    pub(crate) fn column_view(&mut self, x: i32, z: i32) -> Result<std::borrow::Cow<'_, Column>> {
        if self.surface_columns.contains_key(&(x, z)) {
            return Ok(std::borrow::Cow::Borrowed(&self.surface_columns[&(x, z)]));
        }
        self.compute_column(x, z).map(std::borrow::Cow::Owned)
    }

    fn compute_column(&mut self, x: i32, z: i32) -> Result<Column> {
        let t = self.terrain;
        let mut blocks = vec![Substance::Air; t.height as usize];
        let mut surface = t.min_y;
        let mut floor = t.min_y;
        let mut fluid = None;
        for y in (t.min_y..t.min_y + t.height).rev() {
            let block = self.block([x, y, z]);
            blocks[(y - t.min_y) as usize] = block;
            if block != Substance::Air {
                surface = surface.max(y + 1);
            }
            if block.solid() {
                floor = floor.max(y + 1);
            }
            if block.fluid() && fluid.is_none() {
                fluid = Some(y + 1);
            }
        }
        Ok(Column {
            min_y: t.min_y,
            blocks,
            surface_height: surface,
            ocean_floor: floor,
            fluid_height: fluid,
        })
    }
    /// WORLD_SURFACE_WG only reads the first non-air block. Neighbour
    /// steepness must not pay for ores, aquifers and caves below that block.
    pub fn surface_top(&mut self, x: i32, z: i32) -> Option<(i32, Substance)> {
        if self.display {
            if let Some(top) = self.display_tops.get(&(x,z)) { return *top; }
            let top = self.display_top(x,z);
            self.display_tops.insert((x,z),top);
            return top;
        }
        if let Some(top) = self.neighbour_tops.get(&(x, z)) {
            crate::prof::hit(&crate::prof::SURFACE.top_reuses);
            return *top;
        }
        if let Some(shared) = self.shared_tops {
            if let Ok(cache) = shared.lock() {
                if let Some(&top) = cache.get(&(x, z)) {
                    crate::prof::hit(&crate::prof::SURFACE.top_reuses);
                    self.neighbour_tops.insert((x, z), top);
                    return top;
                }
            }
        }
        crate::prof::hit(&crate::prof::SURFACE.top_scans);
        let t = self.terrain;
        let mut found = None;
        let mut y = t.min_y + t.height - 1;
        // Never use the height of another column as an upper bound. A dry
        // proof for just one column cannot advance this shared ceiling.
        if !t.graph.requires_complete_column_order() && self.beard.is_none() && self.scratch.beard == 0. {
            let cx = x.div_euclid(t.cell_width);
            let cz = z.div_euclid(t.cell_width);
            let slot = ((cx & 3) | ((cz & 3) << 2)) as usize;
            match self.clear_sky[slot] {
                Some((a, b, ceiling)) if a == cx && b == cz => y = ceiling,
                _ => {
                    while y >= t.min_y && y.rem_euclid(t.cell_height) == t.cell_height - 1 {
                        let bottom = y + 1 - t.cell_height;
                        if bottom < t.min_y { break; }
                        let base = [cx * t.cell_width, bottom, cz * t.cell_width];
                        if !self.whole_cell_air(base) { break; }
                        y = bottom - 1;
                    }
                    self.clear_sky[slot] = Some((cx, cz, y));
                }
            }
        }
        while y >= t.min_y {
            if let Some(bottom) = self.proven_air_bottom([x, y, z]) {
                y = bottom - 1;
                continue;
            }
            let block = self.block([x, y, z]);
            if block != Substance::Air {
                found = Some((y, block));
                break;
            }
            y -= 1;
        }
        if let Some(shared) = self.shared_tops {
            if let Ok(mut cache) = shared.lock() {
                cache.insert((x, z), found);
            }
        }
        self.neighbour_tops.insert((x, z), found);
        found
    }
    fn display_top(&mut self, x:i32,z:i32) -> Option<(i32,Substance)> {
        let t=self.terrain;
        // This is a route hint only, never a bound used to discard geometry.
        // Likely coasts skip the speculative density walk and use exact fluid
        // semantics immediately; otherwise they would pay for both traversals.
        let likely_land=self.preliminary(x,z)>t.sea_level+24;
        if let Some(y)=if likely_land {self.density_surface(x,z)} else {None} {
            // Keep shorelines and low/underwater terrain on the complete fluid
            // query. Check the surface band for wet aquifer boundaries too.
            if y >= t.sea_level+t.cell_height {
                let mut dry=true;
                for yy in y+1..=(y+t.cell_height).min(t.min_y+t.height-1) {
                    if self.block([x,yy,z])!=Substance::Air {dry=false;break;}
                }
                if dry {return Some((y,self.block([x,y,z])));}
            }
        }
        self.display=false;
        let result=self.surface_top(x,z);
        self.display=true;
        result
    }
    /// Validate the proposed visible liquid band with the world's actual
    /// aquifer. Avoid traversing the entire sky or the whole water column.
    /// Detached fluids outside the checked band remain a visual approximation.
    pub(crate) fn display_fluid_band_matches(&mut self, x:i32, z:i32,
        floor:i32, fluid_y:i32, fluid:i32) -> bool {
        let t = self.terrain;
        if fluid != 0 {
            let expected = if fluid == 2 { Substance::Lava } else { Substance::Water };
            if self.block([x, floor, z]) != expected
                || self.block([x, fluid_y - 1, z]) != expected { return false; }
        }
        let top = if fluid == 0 { floor } else { fluid_y };
        (top..(top + t.cell_height).min(t.min_y + t.height))
            .all(|y| self.block([x, y, z]) == Substance::Air)
    }

    pub(crate) fn display_steep(&mut self,x:i32,y:i32,z:i32)->bool {
        let t=self.terrain;
        let high=(y+2).min(t.min_y+t.height-1);
        let low=(y-2).max(t.min_y);
        let solid=|job:&mut Self,p|{job.scratch.advance_block();job.compute(t.final_density,p,Mode::Cell)>0.};
        (solid(self,[x,high,(z+1).min((z&!15)+15)]) && !solid(self,[x,low,(z-1).max(z&!15)]))
            || (solid(self,[(x-1).max(x&!15),high,z]) && !solid(self,[(x+1).min((x&!15)+15),low,z]))
    }
    /// Highest positive final-density integer. Unknown intervals are searched
    /// in descending order; this does not assume a monotone vertical column.
    pub fn density_surface(&mut self, x: i32, z: i32) -> Option<i32> {
        self.density_surface_guided(x, z, None)
    }

    pub(crate) fn density_surface_guided(&mut self, x: i32, z: i32, floor: Option<i32>) -> Option<i32> {
        let t = self.terrain;
        if t.graph.requires_complete_column_order() || self.beard.is_some() || self.scratch.beard != 0. { return None; }
        if let Some((point, height)) = self.density_height {
            if point == (x,z) { return height; }
        }
        let height = self.search_density_surface(x,z,floor);
        // Both a top and a fully empty column are proven by the descending
        // search. Reuse only at exactly the same coordinate, never next door.
        self.density_height = Some(((x,z), height));
        height
    }

    fn search_density_surface(&mut self, x: i32, z: i32, floor: Option<i32>) -> Option<i32> {
        let t = self.terrain;
        // Reuse a proof for the entire horizontal cell, never a sampled height.
        // Every cell above this ceiling was proven non-positive at every X/Z;
        // lower unknown cells still use the original descending interval search.
        let horizontal = (x.div_euclid(t.cell_width), z.div_euclid(t.cell_width));
        let ceiling = self.reuse_density_cells.then(|| self.density_ceiling.get(&horizontal).copied()).flatten();
        // Use an existing whole-cell proof first. Otherwise enter the
        // compiled air scan directly, then continue from its first unknown
        // cell without restarting at the top of the world.
        let start = ceiling.unwrap_or_else(|| {
            let top = t.min_y + t.height;
            if self.display {
                if let Some(plan) = t.sky {
                    return plan.ceiling(
                        &t.graph, &mut self.scratch, [x, z], t.min_y, top, self.reuse_density_cells,
                    );
                }
            }
            top
        });
        let mut proved_ceiling = ceiling.is_some();
        for bottom in (t.min_y..start).step_by(t.cell_height as usize).rev() {
            if self.reuse_density_cells {
                let base = [x.div_euclid(t.cell_width)*t.cell_width, bottom,
                    z.div_euclid(t.cell_width)*t.cell_width];
                let empty = if let Some(&empty) = self.density_cells.get(&base) { empty } else {
                    let sign = t.graph.surface_cell_sign(base, bottom+t.cell_height-1, &mut self.scratch);
                    #[cfg(test)]
                    exterior_batch_probe::record_cell(sign);
                    let empty = sign == crate::density::SurfaceSign::NonPositive;
                    // Bound retained work even when a caller visits many cells.
                    if self.density_cells.len() < 16384 { self.density_cells.insert(base, empty); }
                    empty
                };
                if empty { continue; }
                if !proved_ceiling {
                    if self.density_ceiling.len() < 256 {
                        self.density_ceiling.insert(horizontal, bottom+t.cell_height);
                    }
                    proved_ceiling = true;
                }
            }
            let top = bottom + t.cell_height - 1;
            // A GPU boundary only splits the search in this cell. Prove every
            // block above it, including detached layers, using the native DAG.
            // Even a wrong or stale hint cannot change the highest solid block.
            if let Some(h) = floor.filter(|&h| h > bottom && h <= top + 1) {
                if h <= top {
                    if let Some(y) = self.density_interval(x, z, h, top) { return Some(y); }
                }
                self.scratch.advance_block();
                if self.compute(t.final_density, [x,h-1,z], Mode::Cell) > 0. { return Some(h-1); }
                if h > bottom + 1 {
                    if let Some(y) = self.density_interval(x, z, bottom, h-2) { return Some(y); }
                }
            } else if let Some(y) = self.density_interval(x, z, bottom, top) { return Some(y); }
        }
        if self.reuse_density_cells && !proved_ceiling && self.density_ceiling.len() < 256 {
            self.density_ceiling.insert(horizontal, t.min_y);
        }
        None
    }
    fn density_interval(&mut self, x: i32, z: i32, bottom: i32, top: i32) -> Option<i32> {
        let t = self.terrain;
        if bottom == top {
            self.scratch.advance_block();
            return (self.compute(t.final_density,[x,top,z],Mode::Cell)>0.).then_some(top);
        }
        let sign = t.graph.surface_sign([x,bottom,z],top,&mut self.scratch);
        #[cfg(test)]
        exterior_batch_probe::record_range(sign);
        match sign {
            crate::density::SurfaceSign::NonPositive=>return None,
            crate::density::SurfaceSign::Positive=>return Some(top),
            crate::density::SurfaceSign::Unknown=>{}
        }
        if top-bottom<=2 {
            for y in (bottom..=top).rev() {
                self.scratch.advance_block();
                if self.compute(t.final_density,[x,y,z],Mode::Cell)>0. { return Some(y); }
            }
            return None;
        }
        let middle = bottom+(top-bottom)/2;
        self.density_interval(x,z,middle+1,top).or_else(||self.density_interval(x,z,bottom,middle))
    }
    /// Prove the rest of this interpolation cell is entirely air. No height
    /// monotonicity assumption: unbounded density nodes or unproven aquifer
    /// states keep the original per-block query. Only exterior scans call it.
    pub fn proven_air_bottom(&mut self, p: [i32; 3]) -> Option<i32> {
        let t = self.terrain;
        if t.graph.requires_complete_column_order() || self.beard.is_some() || self.scratch.beard != 0. {
            return None;
        }
        let bottom = p[1].div_euclid(t.cell_height) * t.cell_height;
        // Try once per cell. Unproven cells use the normal block loop.
        if p[1] != bottom + t.cell_height - 1 || bottom < t.min_y { return None; }
        let base = [p[0].div_euclid(t.cell_width) * t.cell_width,
            bottom, p[2].div_euclid(t.cell_width) * t.cell_width];
        // A failed whole-cell proof is reusable too: it does not claim that
        // any individual column is occupied. Keep the original column/aquifer
        // fallback below, without repeating the same whole-cell solve.
        let empty = self.whole_cell_air(base);
        if empty { return Some(bottom); }
        if t.graph.column_range(t.final_density, [p[0], bottom, p[2]], p[1], &mut self.scratch).1 >= 0. {
            return None;
        }
        if !t.aquifers {
            return (self.global([p[0], bottom, p[2]]).at(bottom) == Substance::Air
                && self.global(p).at(p[1]) == Substance::Air).then_some(bottom);
        }
        // Cover every nearest-three candidate. Equal dry levels have zero pressure;
        // differing levels need the stronger, exact dry-air pressure certificate.
        let gx = (p[0] - 5).div_euclid(16);
        let gz = (p[2] - 5).div_euclid(16);
        let mut dry = dry_air::DryProof::new(t.reuse_dry_air);
        if self.global([p[0], bottom, p[2]]).at(bottom) == Substance::Lava { return None; }
        for dx in 0..=1 {
            for gy in (bottom + 1).div_euclid(12)-1..=(p[1]+1).div_euclid(12)+1 {
                for dz in 0..=1 {
                    let q = self.aquifer_location([gx+dx, gy, gz+dz]);
                    let f = self.status(q);
                    if !dry.include(f, bottom) {
                        return None;
                    }
                }
            }
        }
        Some(bottom)
    }

    fn whole_cell_air(&mut self, base: [i32; 3]) -> bool {
        if let Some(&empty) = self.proven_air_cells.get(&base) { return empty; }
        let empty = self.prove_air_cell(base);
        if self.proven_air_cells.len() < 16384 { self.proven_air_cells.insert(base, empty); }
        empty
    }

    fn prove_air_cell(&mut self, base: [i32; 3]) -> bool {
        let t = self.terrain;
        let top = base[1] + t.cell_height - 1;
        if !(t.graph.cell_range(t.final_density, base, top, &mut self.scratch).1 < 0.) {
            return false;
        }
        self.dry_cell(base, false)
    }

    fn dry_cell(&mut self, base: [i32; 3], height_only: bool) -> bool {
        let t = self.terrain;
        let top = base[1] + t.cell_height - 1;
        // Coastal lava ceilings can vary within one cell below sea level.
        if t.ftf.is_some() && base[1] < t.sea_level { return false; }
        if !t.aquifers {
            return self.global(base).at(base[1]) == Substance::Air
                && self.global([base[0], top, base[2]]).at(top) == Substance::Air;
        }
        if self.global(base).at(base[1]) == Substance::Lava { return false; }
        // Union of every nearest-three candidate over the entire cell.
        // Dry at the lowest Y means dry everywhere above it; differing levels
        // additionally need the pressure certificate for every candidate pair.
        let mut dry = dry_air::DryProof::new(t.reuse_dry_air);
        for gx in (base[0]-5).div_euclid(16)..=(base[0]+t.cell_width-1-5).div_euclid(16)+1 {
            for gy in (base[1]+1).div_euclid(12)-1..=(top+1).div_euclid(12)+1 {
                for gz in (base[2]-5).div_euclid(16)..=(base[2]+t.cell_width-1-5).div_euclid(16)+1 {
                    let q = self.aquifer_location([gx,gy,gz]);
                    let f = if height_only {
                        // Only a pure height plan may be queried ahead of order.
                        // fluid_full returns global at the centre before any
                        // other offset or fluid noise when y - 12 > h + 8.
                        if self.preliminary(q[0], q[2]) >= q[1] - 20 {
                            return false;
                        }
                        self.global(q)
                    } else {
                        self.status(q)
                    };
                    if !dry.include(f, base[1]) {
                        return false;
                    }
                }
            }
        }
        true
    }

    fn aquifer_location(&mut self, g: [i32; 3]) -> [i32; 3] {
        if let Some(&q) = self.locations.get(&g) { return q; }
        let mut r = self.terrain.aquifer_random.at(g[0], g[1], g[2]);
        let q = [g[0]*16 + r.next_bounded(10), g[1]*12 + r.next_bounded(9), g[2]*16 + r.next_bounded(10)];
        if self.locations.len() < 16384 { self.locations.insert(g, q); }
        q
    }

    // Above the density floor the density is nonpositive. Zero is the
    // conservative upper bound: if even this passes the pressure test, the
    // column is wet. Ambiguous barriers go through the normal surface query.
    pub(crate) fn preview_has_water(&mut self, x: i32, y: i32, z: i32) -> bool {
        self.substance([x, y, z], 0.) == Substance::Water
    }

    fn base_substance(&mut self, p: [i32; 3]) -> Substance {
        crate::prof::hit(&crate::prof::SURFACE.block_calls);
        let t = self.terrain;
        {
            let _prof = crate::prof::Scope::new(&crate::prof::SURFACE.block_prepare);
            t.graph
                .prepare_cell(t.final_density, p, t.min_y, t.height, &mut self.scratch);
            self.scratch.advance_block();
        }
        let d = {
            let _prof = crate::prof::Scope::new(&crate::prof::SURFACE.block_density);
            // NoiseChunk wraps finalDensity+beardifier in CacheAllInCell.
            t.graph
                .final_cell_value(p, &self.scratch)
                .unwrap_or_else(|| self.compute(t.final_density, p, Mode::Cell))
                + self.beard.map_or(self.scratch.beard, |b| b.compute(p))
        };
        {
            let _prof = crate::prof::Scope::new(&crate::prof::SURFACE.block_substance);
            self.substance(p, d)
        }
    }
    pub fn block(&mut self, p: [i32; 3]) -> Substance {
        let state = self.base_substance(p);
        self.with_ore(p, state)
    }
    fn with_ore(&mut self, p: [i32; 3], state: Substance) -> Substance {
        let t = self.terrain;
        if state != Substance::Default || !t.ores {
            return state;
        }
        {
            let _prof = crate::prof::Scope::new(&crate::prof::SURFACE.block_ore);
            self.ore(p).unwrap_or(Substance::Default)
        }
    }
    fn substance(&mut self, p: [i32; 3], density: f64) -> Substance {
        let t = self.terrain;
        let y = p[1];
        if density > 0. {
            return Substance::Default;
        }
        let global = self.global(p).at(y);
        if !t.aquifers || global == Substance::Lava {
            return global;
        }
        let (distances, positions) = self.nearby_nearest(p);
        let a = self.status(positions[0]);
        let state = a.at(y);
        // Measurement build only; see the `skip-aquifer` feature. Returning here
        // keeps the 12-candidate nearest-aquifer scan but drops every `status` and
        // `fluid` call, so the difference from the unskipped run sizes the scan.
        #[cfg(feature = "skip-aquifer")]
        return state;
        let s01 = similarity(distances[0], distances[1]);
        if s01 <= 0. {
            return state;
        }
        if state == Substance::Water && self.global([p[0], y - 1, p[2]]).at(y - 1) == Substance::Lava {
            return state;
        }
        let mut barrier = None;
        let b = self.status(positions[1]);
        if density + s01 * self.pressure(p, a, b, &mut barrier) > 0. {
            return Substance::Default;
        }
        let c = self.status(positions[2]);
        let s02 = similarity(distances[0], distances[2]);
        if s02 > 0. && density + s01 * s02 * self.pressure(p, a, c, &mut barrier) > 0. {
            return Substance::Default;
        }
        let s12 = similarity(distances[1], distances[2]);
        if s12 > 0. && density + s01 * s12 * self.pressure(p, b, c, &mut barrier) > 0. {
            return Substance::Default;
        }
        state
    }
    fn pressure(&mut self, p: [i32; 3], a: Fluid, b: Fluid, barrier: &mut Option<f64>) -> f64 {
        let y = p[1];
        let sa = a.at(y);
        let sb = b.at(y);
        if (sa == Substance::Lava && sb == Substance::Water)
            || (sa == Substance::Water && sb == Substance::Lava)
        {
            return 2.;
        }
        let delta = (a.level - b.level).abs();
        if delta == 0 {
            return 0.;
        }
        let middle = 0.5 * (a.level + b.level) as f64;
        let offset = y as f64 + 0.5 - middle;
        let edge = delta as f64 / 2. - offset.abs();
        let pressure = if offset > 0. {
            if edge > 0. {
                edge / 1.5
            } else {
                edge / 2.5
            }
        } else {
            let v = 3. + edge;
            if v > 0. {
                v / 3.
            } else {
                v / 10.
            }
        };
        let noise = if (-2.0..=2.0).contains(&pressure) {
            *barrier.get_or_insert_with(|| self.compute(self.terrain.barrier, p, Mode::Block))
        } else {
            0.
        };
        2. * (noise + pressure)
    }
    fn status(&mut self, p: [i32; 3]) -> Fluid {
        // Deliberately not counted: this runs ~1200 times per column inside
        // `substance`, and an atomic on that path blocks inlining and roughly
        // doubles the column cost.
        if let Some(&v) = self.fluids.get(&p) {
            return v;
        }
        let result = self.fluid(p);
        if self.fluids.len() < 16384 {
            self.fluids.insert(p, result);
        }
        result
    }
    fn fluid(&mut self, p: [i32; 3]) -> Fluid {
        crate::prof::hit(&crate::prof::SURFACE.fluid_calls);
        let t = self.terrain;
        let key = (p[0] & !3, p[2] & !3);
        if (!t.graph.has_stateful_queries() || t.graph.has_initial_height_plan()) && !self.levels.contains_key(&key) {
            // The centre aquifer test returns global when h < y - 20. Prove
            // only that inequality; finding h itself would search the ground
            // even for candidates hundreds of blocks above it. No monotonic
            // assumption: bound the entire remaining initial-density range.
            let bottom = (p[1] - 20 + t.cell_height - 1).div_euclid(t.cell_height) * t.cell_height;
            let top = t.min_y + t.height;
            if bottom > top || (bottom >= t.min_y && t.graph.single_range(
                t.initial, [key.0, bottom, key.1], top, &mut self.scratch).1 <= 0.390625) {
                return self.global(p);
            }
        }
        self.fluid_full(p)
    }
    fn fluid_full(&mut self, p: [i32; 3]) -> Fluid {
        const OFFSETS: [[i32; 2]; 13] = [
            [0, 0],
            [-2, -1],
            [-1, -1],
            [0, -1],
            [1, -1],
            [-3, 0],
            [-2, 0],
            [-1, 0],
            [1, 0],
            [-2, 1],
            [-1, 1],
            [0, 1],
            [1, 1],
        ];
        let t = self.terrain;
        let [x, y, z] = p;
        let global = self.global(p);
        let mut min = i32::MAX;
        let mut surface_water = false;
        for [dx, dz] in OFFSETS {
            let xx = x + dx * 16;
            let zz = z + dz * 16;
            let h = self.preliminary(xx, zz);
            let water_y = h.wrapping_add(8);
            let center = dx == 0 && dz == 0;
            if center && y - 12 > water_y {
                return global;
            }
            let above = y + 12 > water_y;
            if above || center {
                let status = self.global([xx, water_y, zz]);
                if status.at(water_y) != Substance::Air {
                    if center {
                        surface_water = true
                    }
                    if above {
                        return status;
                    }
                }
            }
            min = min.min(h);
        }
        let deep_dark = self.compute(t.erosion, p, Mode::Single) < -0.225f32 as f64
            && self.compute(t.depth, p, Mode::Single) > 0.9f32 as f64;
        let (lower, upper) = if deep_dark {
            (-1., -1.)
        } else {
            let delta = min.wrapping_add(8).wrapping_sub(y);
            let amount = if surface_water {
                clamped_lerp(delta as f64 / 64., 1., 0.)
            } else {
                0.
            };
            let flood = self.compute(t.floodedness, p, Mode::Single).clamp(-1., 1.);
            (
                flood - (-0.8 + (1. - amount) * (0.4 - -0.8)),
                flood - (-0.3 + (1. - amount) * (0.8 - -0.3)),
            )
        };
        let level = if upper > 0. {
            global.level
        } else if lower > 0. {
            let gx = x.div_euclid(16);
            let gy = y.div_euclid(40);
            let gz = z.div_euclid(16);
            let spread = self.compute(t.spread, [gx, gy, gz], Mode::Single) * 10.;
            min.min(gy * 40 + 20 + (spread / 3.).floor() as i32 * 3)
        } else {
            WAY_BELOW_MIN_Y
        };
        let mut kind = global.kind;
        if level <= -10
            && level != WAY_BELOW_MIN_Y
            && kind != Substance::Lava
            && self
                .compute(
                    t.lava,
                    [x.div_euclid(64), y.div_euclid(40), z.div_euclid(64)],
                    Mode::Single,
                )
                .abs()
                > 0.3
        {
            kind = Substance::Lava
        }
        Fluid { level, kind }
    }
    fn ore(&mut self, p: [i32; 3]) -> Option<Substance> {
        let t = self.terrain;
        let v = self.compute(t.vein_toggle, p, Mode::Block);
        let copper = v > 0.;
        let (min, max) = if copper { (0, 50) } else { (-60, -8) };
        let edge = (max - p[1]).min(p[1] - min);
        if edge < 0 {
            return None;
        }
        let strength = v.abs();
        if strength + clamped_lerp(edge as f64 / 20., -0.2, 0.) < 0.4f32 as f64 {
            return None;
        }
        let mut r = t.ore_random.at(p[0], p[1], p[2]);
        if r.next_float() > 0.7 || self.compute(t.vein_ridged, p, Mode::Block) >= 0. {
            return None;
        }
        let richness = clamped_lerp(
            (strength - 0.4f32 as f64) / (0.6f32 as f64 - 0.4f32 as f64),
            0.1f32 as f64,
            0.3f32 as f64,
        );
        Some(
            if (r.next_float() as f64) < richness
                && self.compute(t.vein_gap, p, Mode::Block) > -0.3f32 as f64
            {
                if r.next_float() < 0.02 {
                    if copper {
                        Substance::RawCopper
                    } else {
                        Substance::RawIron
                    }
                } else if copper {
                    Substance::CopperOre
                } else {
                    Substance::IronOre
                }
            } else if copper {
                Substance::Granite
            } else {
                Substance::Tuff
            },
        )
    }
}
impl<'a> Job<'a> {
    pub(crate) fn resume(terrain: &'a Terrain, work: SurfaceWork) -> Self {
        Self { terrain, scratch: work.scratch, beard: None, display: false,
            reuse_density_cells: false, density_cells: work.density_cells, density_ceiling: work.density_ceiling,
            density_height: work.density_height,
            display_tops: work.display_tops, levels: work.levels,
            nearby: aquifer_nearby::Nearby::default(),
            locations: work.locations, fluids: work.fluids, neighbour_tops: work.tops,
            clear_sky: [None; 16],
            proven_air_cells: work.proven_air_cells,
            surface_columns: HashMap::default(), surface_bottoms: HashMap::default(),
            surface_tops: HashMap::default(), shared_tops: None }
    }
}
fn similarity(a: i32, b: i32) -> f64 {
    1. - (b - a).abs() as f64 / 25.
}

#[cfg(test)]
mod exterior_batch_probe {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{Duration, Instant};

    type Request = (i32, i32, i32, i32, i32);
    static CELL_COUNTS: [AtomicU64; 3] = [AtomicU64::new(0), AtomicU64::new(0), AtomicU64::new(0)];
    static RANGE_COUNTS: [AtomicU64; 3] = [AtomicU64::new(0), AtomicU64::new(0), AtomicU64::new(0)];

    fn index(sign: crate::density::SurfaceSign) -> usize {
        match sign {
            crate::density::SurfaceSign::NonPositive => 0,
            crate::density::SurfaceSign::Positive => 1,
            crate::density::SurfaceSign::Unknown => 2,
        }
    }

    pub(super) fn record_cell(sign: crate::density::SurfaceSign) {
        CELL_COUNTS[index(sign)].fetch_add(1, Ordering::Relaxed);
    }

    pub(super) fn record_range(sign: crate::density::SurfaceSign) {
        RANGE_COUNTS[index(sign)].fetch_add(1, Ordering::Relaxed);
    }

    fn profile_bounds(terrain: &Terrain, requests: &[Request]) {
        for slot in CELL_COUNTS.iter().chain(RANGE_COUNTS.iter()) {
            slot.store(0, Ordering::Relaxed);
        }
        for &(x, z, _, _, _) in requests {
            let mut job = terrain.job(x, z, true).unwrap();
            job.reuse_density_cells = true;
            std::hint::black_box(job.density_surface(x, z));
        }
        let cell: Vec<_> = CELL_COUNTS.iter().map(|count| count.load(Ordering::Relaxed)).collect();
        let range: Vec<_> = RANGE_COUNTS.iter().map(|count| count.load(Ordering::Relaxed)).collect();
        eprintln!("BOUND_COUNTS requests={} cell_nonpositive={} cell_positive={} cell_unknown={} interval_nonpositive={} interval_positive={} interval_unknown={}",
            requests.len(), cell[0], cell[1], cell[2], range[0], range[1], range[2]);
    }

    fn shared_footprints(t: &Terrain, requests: &[Request]) -> Result<(Vec<Option<Vec<u8>>>, usize)> {
        let mut jobs = HashMap::default();
        let mut results = Vec::with_capacity(requests.len());
        for &(x, z, step, bottom, top) in requests {
            let mut occupied = vec![0; (top - bottom) as usize];
            let mut remaining = occupied.len();
            let mut rejected = false;
            for dz in 0..step {
                for dx in 0..step {
                    let xx = x + dx;
                    let zz = z + dz;
                    let cell = (xx.div_euclid(t.cell_width), zz.div_euclid(t.cell_width));
                    if !jobs.contains_key(&cell) {
                        jobs.insert(cell, t.job(xx, zz, true)?);
                    }
                    let job = jobs.get_mut(&cell).unwrap();
                    for y in (bottom..top).rev() {
                        let index = (y - bottom) as usize;
                        if occupied[index] != 0 {
                            continue;
                        }
                        let solid = job.base_substance([xx, y, zz]) != Substance::Air;
                        if dx == 0 && dz == 0 && y == top - 1 && !solid {
                            rejected = true;
                            break;
                        }
                        if solid {
                            occupied[index] = 1;
                            remaining -= 1;
                        }
                    }
                    if rejected || remaining == 0 {
                        break;
                    }
                }
                if rejected || remaining == 0 {
                    break;
                }
            }
            results.push(if rejected { None } else { Some(occupied) });
        }
        let retained_scratch = jobs.values().map(|job: &Job<'_>| job.scratch.retained_bytes()).sum();
        Ok((results, retained_scratch))
    }

    fn legacy_batch(t: &Terrain, requests: &[Request]) -> Result<Option<Vec<Option<Vec<u8>>>>> {
        if t.graph.requires_complete_column_order() || t.graph.has_stateful_queries() { return Ok(None); }
        let mut cells = FxHashSet::default();
        let mut overlap = false;
        for &(x, z, step, _, _) in requests {
            let mut local = FxHashSet::default();
            for dz in 0..step { for dx in 0..step {
                let cell = ((x + dx).div_euclid(t.cell_width), (z + dz).div_euclid(t.cell_width));
                if local.insert(cell) && !cells.insert(cell) { overlap = true; }
                if cells.len() > 8 { return Ok(None); }
            }}
        }
        if !overlap { return Ok(None); }
        Ok(Some(shared_footprints(t, requests)?.0))
    }

    fn chunk_footprints(t: &Terrain, requests: &[Request]) -> Result<(Vec<Option<Vec<u8>>>, usize)> {
        let width = t.cell_width.max(16);
        let mut jobs = HashMap::default();
        let mut results = Vec::with_capacity(requests.len());
        for &(x, z, step, bottom, top) in requests {
            let mut occupied = vec![0; (top - bottom) as usize];
            let mut missing = occupied.len();
            let mut rejected = false;
            for dz in 0..step {
                for dx in 0..step {
                    let (xx, zz) = (x + dx, z + dz);
                    let scope = (xx.div_euclid(width), zz.div_euclid(width));
                    if !jobs.contains_key(&scope) {
                        jobs.insert(scope, t.job(xx, zz, t.cell_width >= 16)?);
                    }
                    let job = jobs.get_mut(&scope).unwrap();
                    for y in (bottom..top).rev() {
                        let i = (y - bottom) as usize;
                        if occupied[i] != 0 { continue; }
                        let solid = job.base_substance([xx, y, zz]) != Substance::Air;
                        if dx == 0 && dz == 0 && y == top - 1 && !solid { rejected = true; break; }
                        if solid { occupied[i] = 1; missing -= 1; }
                    }
                    if rejected || missing == 0 { break; }
                }
                if rejected || missing == 0 { break; }
            }
            results.push(if rejected { None } else { Some(occupied) });
        }
        let bytes = jobs.values().map(|job: &Job<'_>| job.scratch.retained_bytes()).sum();
        Ok((results, bytes))
    }

    fn median(times: &mut [Duration]) -> f64 {
        times.sort();
        times[times.len() / 2].as_secs_f64() * 1000.
    }

    #[test]
    fn production_batch_matches_exact_scalar_and_limits_workspace() {
        let fixture = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/worldgen/overworld.json");
        let document = serde_json::from_str(&std::fs::read_to_string(fixture).unwrap()).unwrap();
        let terrain = Terrain::from_document(917, &document).unwrap();
        assert!(!terrain.graph.has_stateful_queries());
        for step in [1, 2, 4] {
            let mut requests = Vec::new();
            for x in -49..-41 {
                let top = terrain.base_column(x, 33).unwrap().surface_height;
                requests.push((x, 33, step, terrain.sea_level - 16, top));
            }
            let expected: Vec<_> = requests.iter().map(|&(x,z,step,bottom,top)|
                terrain.exterior_footprint(x,z,step,bottom,top).unwrap()).collect();
            assert_eq!(terrain.exterior_footprints(&requests).unwrap(), Some(expected));
        }
        let scattered: Vec<_> = (0..8).map(|index| (index * 64, 0, 1, 47, 64)).collect();
        assert!(terrain.exterior_footprints(&scattered).unwrap().is_none());
        let too_many = vec![(0, 0, 1, 47, 64); 9];
        assert!(terrain.exterior_footprints(&too_many).is_err());
    }

    #[test]
    #[ignore = "offline benchmark; optional VSS_SAMPLING_DOCUMENT and VSS_SAMPLING_SEED"]
    fn adjacent_footprint_reuse() {
        let (document, seed, centres) = match std::env::var("VSS_SAMPLING_DOCUMENT") {
            Ok(path) => {
                let mut value: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap();
                if let Ok(registries) = std::env::var("VSS_SAMPLING_REGISTRIES") {
                    let registries: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(registries).unwrap()).unwrap();
                    for (key, item) in registries.as_object().unwrap() {
                        if value.get(key).is_none() { value[key] = item.clone(); }
                    }
                }
                let seed = std::env::var("VSS_SAMPLING_SEED").ok().map(|value| value.parse().unwrap())
                    .unwrap_or(5052304137288917019_i64);
                (value, seed, vec![(424, -348), (448, -479), (-4588, -1531), (1605, -1456)])
            }
            Err(_) => {
                let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                    .join("tests/fixtures/worldgen/overworld.json");
                (serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap(), 917,
                    vec![(-49, 33), (127, -65)])
            }
        };
        let terrain = Terrain::from_document(seed, &document).unwrap();
        assert!(!terrain.graph.requires_complete_column_order(), "full-column graph cannot share jobs");
        for step in [1, 2, 4] {
            let mut requests = Vec::new();
            for &(center_x, center_z) in &centres {
                for dz in -2..=2 {
                    for dx in -2..=2 {
                        let x = center_x + dx * step;
                        let z = center_z + dz * step;
                        let top = terrain.base_column(x, z).unwrap().surface_height;
                        let bottom = terrain.sea_level - 16;
                        if top > bottom && top <= terrain.min_y + terrain.height {
                            requests.push((x, z, step, bottom, top));
                        }
                    }
                }
            }
            assert!(!requests.is_empty());
            let mut baseline_times = Vec::new();
            let mut shared_times = Vec::new();
            let mut baseline_counts = (0, 0, 0);
            let mut shared_counts = (0, 0, 0);
            let mut memory_bytes = 0;
            for round in 0..14 {
                let mut baseline = None;
                let mut shared = None;
                for candidate in if round % 2 == 0 { [false, true] } else { [true, false] } {
                    crate::prof::reset();
                    let start = Instant::now();
                    if candidate {
                        let (result, retained) = shared_footprints(&terrain, &requests).unwrap();
                        shared_times.push(start.elapsed());
                        shared_counts = (crate::prof::block_calls(), crate::prof::noise_evals(),
                            crate::prof::evals().into_iter().sum());
                        memory_bytes = retained;
                        shared = Some(result);
                    } else {
                        let result: Vec<_> = requests.iter().map(|&(x, z, step, bottom, top)|
                            terrain.exterior_footprint(x, z, step, bottom, top).unwrap()).collect();
                        baseline_times.push(start.elapsed());
                        baseline_counts = (crate::prof::block_calls(), crate::prof::noise_evals(),
                            crate::prof::evals().into_iter().sum());
                        baseline = Some(result);
                    }
                }
                assert_eq!(baseline, shared, "footprint changed at step {step}, round {round}");
            }
            let baseline_ms = median(&mut baseline_times[1..]);
            let shared_ms = median(&mut shared_times[1..]);
            eprintln!("FOOTPRINT_COMPARE step={step} requests={} baseline_ms={baseline_ms:.3} shared_ms={shared_ms:.3} ratio={:.3} baseline_block={} shared_block={} baseline_noise={} shared_noise={} baseline_graph={} shared_graph={} shared_scratch_bytes={memory_bytes}",
                requests.len(), baseline_ms / shared_ms, baseline_counts.0, shared_counts.0,
                baseline_counts.1, shared_counts.1, baseline_counts.2, shared_counts.2);
            let mut scalar_times = Vec::new();
            let mut production_times = Vec::new();
            let mut chunk_times = Vec::new();
            let mut chunk_bytes = 0;
            let mut reused_batches = 0;
            for round in 0..14 {
                let mut scalar = None;
                let mut batched = None;
                let mut chunked = None;
                for candidate in if round % 2 == 0 { [0, 1, 2] } else { [2, 1, 0] } {
                    let start = Instant::now();
                    if candidate == 1 {
                        let mut result = Vec::with_capacity(requests.len());
                        let mut hits = 0;
                        for batch in requests.chunks(8) {
                            if let Some(values) = legacy_batch(&terrain, batch).unwrap() {
                                result.extend(values);
                                hits += 1;
                            } else {
                                result.extend(batch.iter().map(|&(x, z, step, bottom, top)|
                                    terrain.exterior_footprint(x, z, step, bottom, top).unwrap()));
                            }
                        }
                        production_times.push(start.elapsed());
                        reused_batches = hits;
                        batched = Some(result);
                    } else if candidate == 0 {
                        let result: Vec<_> = requests.iter().map(|&(x, z, step, bottom, top)|
                            terrain.exterior_footprint(x, z, step, bottom, top).unwrap()).collect();
                        scalar_times.push(start.elapsed());
                        scalar = Some(result);
                    } else {
                        let mut result = Vec::with_capacity(requests.len());
                        for batch in requests.chunks(8) {
                            if let Some(values) = terrain.exterior_footprints(batch).unwrap() { result.extend(values); }
                            else { result.extend(batch.iter().map(|&(x,z,step,bottom,top)|
                                terrain.exterior_footprint(x,z,step,bottom,top).unwrap())); }
                        }
                        chunk_times.push(start.elapsed());
                        chunked = Some(result);
                    }
                }
                assert_eq!(scalar, batched, "production batch changed footprint at step {step}, round {round}");
                for batch in requests.chunks(8) {
                    let (_, bytes) = chunk_footprints(&terrain, batch).unwrap();
                    chunk_bytes = chunk_bytes.max(bytes);
                }
                assert_eq!(scalar, chunked, "chunk batch changed footprint at step {step}, round {round}");
            }
            let scalar_ms = median(&mut scalar_times[1..]);
            let production_ms = median(&mut production_times[1..]);
            eprintln!("FOOTPRINT_PRODUCTION step={step} requests={} reused_batches={reused_batches} total_batches={} scalar_ms={scalar_ms:.3} production_ms={production_ms:.3} ratio={:.3}",
                requests.len(), requests.len().div_ceil(8), scalar_ms / production_ms);
            let chunk_ms = median(&mut chunk_times[1..]);
            let reused = requests.chunks(8).filter(|batch| terrain.exterior_footprints(batch).unwrap().is_some()).count();
            eprintln!("FOOTPRINT_CHUNK step={step} requests={} production_ms={production_ms:.3} chunk_ms={chunk_ms:.3} ratio={:.3} reused_batches={reused} scratch_upper_bound_bytes={chunk_bytes}", requests.len(), production_ms / chunk_ms);
            profile_bounds(&terrain, &requests);
        }
    }

    #[test]
    fn bounded_batch_preserves_full_depth_roofs_fluids_and_sheltered_caches() {
        use serde_json::json;
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
        for file in ["overworld.json", "amplified.json", "nether.json", "end.json"] {
            let original: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(root.join(file)).unwrap()).unwrap();
            for horizontal in [1, 2, 3, 4, 5, 8, 16] {
                for sheltered in [false, true] {
                    let mut doc = original.clone();
                    doc["settings"]["noise"]["size_horizontal"] = json!(horizontal);
                    if sheltered {
                        let density = doc["settings"]["noise_router"]["final_density"].clone();
                        doc["settings"]["noise_router"]["final_density"] = json!({"type":"minecraft:add",
                            "argument1":density,"argument2":{"type":"minecraft:mul","argument1":0.05,
                            "argument2":{"type":"minecraft:flat_cache","argument":{"type":"minecraft:cache_2d",
                            "argument":{"type":"minecraft:y_clamped_gradient","from_y":-64,"to_y":320,"from_value":-1.,"to_value":1.}}}}});
                    }
                    let t = Terrain::from_document(-917, &doc).unwrap();
                    for step in [1, 2, 4] {
                        let requests: Vec<_> = [(15,-17),(16,-16),(12,-16),(28,-16),(-17,15),(-16,16),(-20,16),(-4,16)]
                            .into_iter().map(|(x,z)| (x,z,step,t.min_y,t.base_column(x,z).unwrap().surface_height.max(t.min_y+1))).collect();
                        let expected: Vec<_> = requests.iter().map(|&(x,z,step,bottom,top)|
                            t.exterior_footprint(x,z,step,bottom,top).unwrap()).collect();
                        if let Some(actual) = t.exterior_footprints(&requests).unwrap() { assert_eq!(actual,expected,"{file} width={horizontal} sheltered={sheltered} step={step}"); }
                        else { assert!(t.graph.requires_complete_column_order() || 16 % t.cell_width != 0); }
                    }
                }
            }
        }
    }

    #[test]
    fn shared_chunk_checks_keep_thin_solid_sheets_and_invalid_roofs() {
        use serde_json::json;
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen/overworld.json");
        let mut doc: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(root).unwrap()).unwrap();
        doc["settings"]["aquifers_enabled"] = json!(false);
        doc["settings"]["noise_router"]["final_density"] = json!({"type":"minecraft:range_choice",
            "input":{"type":"minecraft:y_clamped_gradient","from_y":-64,"to_y":320,"from_value":-64.,"to_value":320.},
            "min_inclusive":105,"max_exclusive":106,"when_out_of_range":-1.,
            "when_in_range":{"type":"minecraft:range_choice","input":{"type":"lithostitched:axis","axis":"x"},
                "min_inclusive":-2,"max_exclusive":-1,"when_in_range":1.,"when_out_of_range":-1.}});
        let t = Terrain::from_document(0,&doc).unwrap();
        for step in [1,2,4] {
            let requests: Vec<_> = [-4,-3,-2,-1,-2,-4,-3,-2].into_iter().map(|x| (x,-4,step,64,106)).collect();
            let expected: Vec<_> = requests.iter().map(|&(x,z,step,bottom,top)| t.exterior_footprint(x,z,step,bottom,top).unwrap()).collect();
            assert_eq!(t.exterior_footprints(&requests).unwrap(),Some(expected));
            let incorrect: Vec<_> = requests.iter().map(|&(x,z,s,b,_)| (x,z,s,b,107)).collect();
            assert_eq!(t.exterior_footprints(&incorrect).unwrap(),Some(vec![None;8]));
        }
    }
}

#[cfg(test)]
mod fluid_bound_tests {
    use super::*;
    use serde_json::json;

    fn fixture(name: &str) -> Value {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/worldgen");
        serde_json::from_str(&std::fs::read_to_string(root.join(name)).unwrap()).unwrap()
    }

    #[test]
    fn failed_whole_cell_proof_keeps_column_fallback_and_survives_workspace_reuse() {
        let mut doc=fixture("overworld.json");
        doc["settings"]["aquifers_enabled"]=json!(false);
        doc["settings"]["noise_router"]["final_density"]=json!({"type":"minecraft:y_clamped_gradient",
            "from_y":64,"to_y":72,"from_value":1.,"to_value":-1.});
        let t=Terrain::from_document(0,&doc).unwrap();
        let mut reused=t.job(-16,-16,false).unwrap();
        for (x,z) in [(-16,-16),(-15,-14),(-14,-15),(-13,-13)] {
            assert_eq!(reused.surface_top(x,z),t.job(-16,-16,false).unwrap().surface_top(x,z));
        }
        assert_eq!(reused.proven_air_cells.get(&[-16,64,-16]),Some(&false));
        let mut resumed=Job::resume(&t,reused.park());
        assert_eq!(resumed.proven_air_cells.get(&[-16,64,-16]),Some(&false));
        resumed.reset_display_chunk(4096,-4096).unwrap();
        assert!(resumed.proven_air_cells.is_empty());
    }

    fn verify_exterior(t: &Terrain) {
        for (x,z) in [(-49,33),(-4,-4),(0,0),(127,-65)] {
            for step in [1,2,4] {
                let roof = t.base_column(x,z).unwrap().surface_height;
                // A true roof, a deliberately wrong roof, and aquifer depth.
                for (bottom,top) in [(t.min_y,roof), (t.min_y,t.min_y+t.height),
                    (t.min_y.max(roof-90),roof), (t.min_y,(t.min_y+40).min(t.min_y+t.height))] {
                    if top<=bottom { continue; }
                    let mut reference=vec![0;(top-bottom) as usize];
                    let anchor=t.base_column(x,z).unwrap();
                    let expected=if anchor.blocks[(top-1-t.min_y) as usize]==Substance::Air { None } else {
                        for dz in 0..step { for dx in 0..step {
                            let col=t.base_column(x+dx,z+dz).unwrap();
                            for y in bottom..top {
                                reference[(y-bottom) as usize] |= u8::from(col.blocks[(y-t.min_y) as usize]!=Substance::Air);
                            }
                        }}
                        Some(reference)
                    };
                    assert_eq!(t.exterior_footprint(x,z,step,bottom,top).unwrap(),expected,
                        "footprint {x},{z} step {step} range {bottom}..{top}");
                }
            }
        }
    }

    #[test]
    fn exterior_union_matches_full_columns_in_every_dimension_and_negative_cell_crossings() {
        for file in ["overworld.json","amplified.json","nether.json","end.json"] {
            verify_exterior(&Terrain::from_document(917,&fixture(file)).unwrap());
        }
    }

    #[test]
    fn exterior_union_preserves_thin_layers_and_stateful_fallback() {
        for wrapper in ["minecraft:cache_once","minecraft:cache_2d","minecraft:flat_cache"] {
            let mut d=fixture("overworld.json");
            d["settings"]["noise_router"]["final_density"]=json!({"type":wrapper,"argument":{
                "type":"minecraft:range_choice",
                "input":{"type":"minecraft:y_clamped_gradient","from_y":-64,"to_y":320,"from_value":-64.,"to_value":320.},
                "min_inclusive":89,"max_exclusive":90,"when_in_range":1.,"when_out_of_range":-1.}});
            verify_exterior(&Terrain::from_document(0,&d).unwrap());
        }
    }

    #[test]
    fn proven_ceiling_keeps_higher_thin_layers_in_neighbouring_columns() {
        let mut d = fixture("overworld.json");
        d["settings"]["noise_router"]["final_density"] = json!({"type":"minecraft:max",
            "argument1":{"type":"minecraft:y_clamped_gradient","from_y":31,"to_y":33,"from_value":1.,"to_value":-1.},
            "argument2":{"type":"minecraft:range_choice",
                "input":{"type":"minecraft:y_clamped_gradient","from_y":-64,"to_y":320,"from_value":-64.,"to_value":320.},
                "min_inclusive":105,"max_exclusive":106,"when_out_of_range":-1.,
                "when_in_range":{"type":"minecraft:range_choice","input":{"type":"lithostitched:axis","axis":"x"},
                    "min_inclusive":-2,"max_exclusive":-1,"when_in_range":1.,"when_out_of_range":-1.}}});
        let t = Terrain::from_document(0, &d).unwrap();
        let mut fast = t.job(-16, -16, false).unwrap();
        fast.reuse_density_cells = true;
        // The first column misses the upper sheet. Its sampled height must
        // never become a ceiling for the next column in the same noise cell.
        assert_eq!(fast.density_surface(-4, -4), Some(31));
        assert!(fast.density_ceiling[&(-1, -1)] > 105);
        assert!(fast.density_ceiling[&(-1, -1)] < t.min_y + t.height);
        let mut fast = Job::resume(&t, fast.park());
        fast.reuse_density_cells = true;
        for (x, z) in [(-2,-4), (-1,-4), (-4,-4), (-2,-1), (0,0)] {
            let mut full = t.job(x, z, false).unwrap();
            let expected = (t.min_y..t.min_y+t.height).rev().find(|&y| {
                full.scratch.advance_block();
                full.compute(t.final_density, [x,y,z], Mode::Cell) > 0.
            });
            assert_eq!(fast.density_surface(x,z), expected, "{x},{z}");
        }
    }

    #[test]
    fn prepared_column_view_preserves_owned_fallback() {
        use std::borrow::Cow;
        let d = fixture("overworld.json");
        let t = Terrain::from_document(917, &d).unwrap();
        let mut job = t.job(-16, 0, false).unwrap();
        let col = job.column_view(-16, 0).unwrap();
        assert!(matches!(col, Cow::Owned(_)));
        let saved = col.into_owned();
        let ptr = saved.blocks.as_ptr();
        job.surface_columns.insert((-16, 0), saved);
        let borrowed = job.column_view(-16, 0).unwrap();
        assert!(matches!(borrowed, Cow::Borrowed(_)));
        assert_eq!(borrowed.blocks.as_ptr(), ptr);
        let copy = job.column(-16, 0).unwrap();
        assert_eq!(copy.blocks, job.surface_columns[&(-16, 0)].blocks);
        assert_ne!(copy.blocks.as_ptr(), ptr);
    }

    #[test]
    fn sparse_rebase_resets_proofs_and_fallback_state_without_reallocating_graph_vectors() {
        let d = fixture("overworld.json");
        let t = Terrain::from_document(917, &d).unwrap();
        let mut reused = t.job(0, 0, false).unwrap();
        let allocation = reused.scratch.retained_bytes();
        for (x,z) in [(0,0),(-17,-65),(4096,8192),(-4096,0),(16,-16),(0,0)] {
            reused.reset_display_chunk(x,z).unwrap();
            assert!(reused.density_cells.is_empty() && reused.density_ceiling.is_empty());
            assert!(reused.surface_columns.is_empty() && reused.neighbour_tops.is_empty());
            assert!(reused.scratch.retained_bytes() >= allocation);
            let mut fresh = t.job(x,z,false).unwrap();
            assert_eq!(reused.density_surface(x,z), fresh.density_surface(x,z));
            // Fill exact fallback aquifer/ore/cache state before the next rebase.
            assert_eq!(reused.column(x,z).unwrap().blocks, fresh.column(x,z).unwrap().blocks);
            reused.reuse_density_cells = true;
            reused.density_surface(x,z);
        }
    }

    #[test]
    fn empty_density_ceiling_cache_is_bounded_and_survives_workspace_reuse() {
        let mut d = fixture("overworld.json");
        d["settings"]["noise_router"]["final_density"] = json!(-1.);
        let t = Terrain::from_document(0, &d).unwrap();
        let mut job = t.job(0,0,false).unwrap();
        job.reuse_density_cells = true;
        for x in -300..300 { assert_eq!(job.density_surface(x*4,0), None); }
        assert_eq!(job.density_ceiling.len(),256);
        assert!(job.density_ceiling.values().all(|&y| y == t.min_y));
        let work = job.park();
        assert!(work.retained_bytes() >= work.density_ceiling.capacity()*64);
        let mut job = Job::resume(&t, work);
        job.reuse_density_cells = true;
        assert_eq!(job.density_surface(-1200,0),None);
        assert_eq!(job.density_surface(4096,0),None);
    }

    fn compare(t: &Terrain, reverse: bool) {
        let mut fast = t.job(-48, 32, false).unwrap();
        let mut full = t.job(-48, 32, false).unwrap();
        for i in 0..16 {
            let x = -97 + i * 17;
            let z = 101 - i * 31;
            let ys: Vec<_> = (t.min_y - 16..=t.min_y + t.height + 24).step_by(5).collect();
            for k in 0..ys.len() {
                let y = ys[if reverse { ys.len() - 1 - k } else { k }];
                let p = [x, y, z];
                let a = fast.fluid(p);
                let b = full.fluid_full(p);
                assert_eq!((a.level, a.kind), (b.level, b.kind), "fluid at {p:?}");
            }
        }
    }

    #[test]
    fn high_aquifer_candidates_match_full_height_search() {
        for file in ["overworld.json", "amplified.json", "nether.json", "end.json"] {
            for seed in [0, -917] {
                compare(&Terrain::from_document(seed, &fixture(file)).unwrap(), seed == 0);
            }
        }
    }

    #[test]
    fn thin_initial_layers_empty_columns_and_stateful_nodes_keep_fluid_levels() {
        for variant in 0..5 {
            let mut d = fixture("overworld.json");
            let axis = json!({"type":"minecraft:y_clamped_gradient", "from_y":-64,
                "to_y":320,"from_value":-64.,"to_value":320.});
            let initial = match variant {
                0 => json!(-1.), // preliminary returns its MAX sentinel.
                1 => json!(1.),  // highest lattice point is solid.
                2 => json!({"type":"minecraft:range_choice","input":axis,
                    "min_inclusive":240,"max_exclusive":241,
                    "when_in_range":1.,"when_out_of_range":-1.}),
                3 => json!({"type":"minecraft:range_choice","input":axis,
                    "min_inclusive":-24,"max_exclusive":-23,
                    "when_in_range":1.,"when_out_of_range":-1.}),
                _ => json!({"type":"minecraft:cache_2d","argument":axis}),
            };
            d["settings"]["noise_router"]["initial_density_without_jaggedness"] = initial;
            let t = Terrain::from_document(917, &d).unwrap();
            compare(&t, false);
            compare(&t, true);
        }
    }
}

#[cfg(test)]
mod sky_tests;
