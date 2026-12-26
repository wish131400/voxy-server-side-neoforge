//! A graph keeps its own FTF runtime alive. Each miss copies all fields of an aligned
//! 16x16 chunk in one JNI call. No native lock is held while the mod is running.
use crate::density::Result;
use jni::{
    objects::{GlobalRef, JFloatArray, JValue},
    JNIEnv, JavaVM,
};
use serde_json::Value;
use std::sync::{Arc, Mutex};

const FIELDS: [&str; 12] = [
    "height",
    "continent",
    "continent_edge",
    "erosion",
    "terrain_erosion",
    "weirdness",
    "biome_region",
    "temperature",
    "moisture",
    "gradient",
    "height_erosion",
    "sediment",
];
const LEN: usize = 256 * FIELDS.len();
type Chunk = Arc<[f32]>;
type Key = (i32, i32);
type Entry = (Key, Chunk);
const WAYS: usize = 8;
const SHARDS: usize = 64;

pub(crate) fn field(name: &str) -> Result<usize> {
    FIELDS
        .iter()
        .position(|n| *n == name)
        .ok_or_else(|| format!("unsupported FTF field {name}"))
}

pub(crate) struct ReadError(pub String);

struct Bridge {
    vm: JavaVM,
    source: GlobalRef,
}

impl Bridge {
    fn read(&self, (x, z): Key) -> Result<Chunk> {
        let mut env = self.vm.attach_current_thread().map_err(|e| e.to_string())?;
        let out = env
            .call_method(
                self.source.as_obj(),
                "read",
                "(II)[F",
                &[JValue::Int(x), JValue::Int(z)],
            )
            .and_then(|v| v.l())
            .map_err(|e| e.to_string())?;
        if out.is_null() {
            return Err("missing FTF cell chunk".into());
        }
        let floats = env.auto_local(JFloatArray::from(out));
        if env.get_array_length(&*floats).map_err(|e| e.to_string())? as usize != LEN {
            return Err("invalid FTF cell chunk length".into());
        }
        let mut data: Arc<[f32]> = Arc::new([0.; LEN]);
        env.get_float_array_region(&*floats, 0, Arc::get_mut(&mut data).unwrap())
            .map_err(|e| e.to_string())?;
        if !data.iter().all(|f| f.is_finite()) {
            return Err("nonfinite FTF cell".into());
        }
        Ok(data)
    }
}

pub(crate) fn bind(env: &mut JNIEnv, doc: &Value) -> Result<Option<Arc<Cells>>> {
    if doc["vss_ftf_cell"] != true {
        return Ok(None);
    }
    let obj = env
        .call_static_method(
            "dev/xantha/vss/client/prediction/FreeTerraForgedNativeCells",
            "current",
            "()Ldev/xantha/vss/client/prediction/FreeTerraForgedNativeCells;",
            &[],
        )
        .and_then(|v| v.l())
        .map_err(|e| format!("FTF runtime binding: {e}"))?;
    if obj.is_null() {
        return Err("missing FTF runtime".into());
    }
    let class = env.get_object_class(&obj).map_err(|e| e.to_string())?;
    env.get_method_id(class, "read", "(II)[F")
        .map_err(|e| e.to_string())?;
    let scale = env
        .call_method(&obj, "terrainScaleFactor", "()I", &[])
        .and_then(|v| v.i())
        .map_err(|e| e.to_string())?;
    if scale <= 0 {
        return Err("invalid FTF terrain scale".into());
    }
    let mut int_value = |name: &str| {
        env.call_method(&obj, name, "()I", &[])
            .and_then(|v| v.i())
            .map_err(|e| e.to_string())
    };
    let lava = int_value("lavaLevel")?;
    let ocean_depth = int_value("oceanDepth")?;
    let mut float_value = |name: &str| {
        env.call_method(&obj, name, "()F", &[])
            .and_then(|v| v.f())
            .map_err(|e| e.to_string())
    };
    let shallow = float_value("shallowOcean")?;
    let coast = float_value("coast")?;
    if !shallow.is_finite()
        || !coast.is_finite()
        || !(0..=4096).contains(&ocean_depth)
        || !(-8192..=8192).contains(&lava)
    {
        return Err("invalid FTF fluid settings".into());
    }
    let fluids = FluidSettings {
        lava,
        ocean_depth,
        shallow,
        coast,
    };
    let bridge = Bridge {
        vm: env.get_java_vm().map_err(|e| e.to_string())?,
        source: env.new_global_ref(obj).map_err(|e| e.to_string())?,
    };
    Ok(Some(Arc::new(Cells::new(scale, fluids, move |k| {
        bridge.read(k)
    }))))
}

struct FluidSettings {
    lava: i32,
    ocean_depth: i32,
    shallow: f32,
    coast: f32,
}

#[cfg(test)]
const TEST_FLUIDS: FluidSettings = FluidSettings {
    lava: -54,
    ocean_depth: 256,
    shallow: 0.25,
    coast: 0.5,
};

// At most 6 MiB shared payload per world. Scratch only retains the last 4x4
// chunk neighbourhood so noise, surface and biome jobs can reuse edge cells.
pub(crate) struct Cells {
    scale: i32,
    fluids: FluidSettings,
    load: Box<dyn Fn(Key) -> Result<Chunk> + Send + Sync>,
    cache: [Mutex<Vec<Entry>>; SHARDS],
}
#[derive(Default)]
pub(crate) struct Pages([Option<Entry>; 16]);

impl Cells {
    fn new(
        scale: i32,
        fluids: FluidSettings,
        load: impl Fn(Key) -> Result<Chunk> + Send + Sync + 'static,
    ) -> Self {
        Self {
            scale,
            fluids,
            load: Box::new(load),
            cache: std::array::from_fn(|_| Mutex::new(Vec::new())),
        }
    }
    // FTF NoiseChunk uses a preset lava ceiling, lowered under oceans.
    // Only columns below the higher of the two ceilings can observe the blend.
    pub(crate) fn lava_level(
        &self,
        pages: &mut Option<Box<Pages>>,
        [x, y, z]: [i32; 3],
        sea: i32,
    ) -> i32 {
        let f = &self.fluids;
        let ocean = sea.wrapping_sub(f.ocean_depth).wrapping_sub(5);
        if f.lava <= ocean || y >= f.lava || y >= sea {
            return f.lava;
        }
        let edge = self.sample(pages, x, z, 2) as f32;
        if edge <= f.shallow {
            ocean
        } else if edge < f.coast && f.coast > f.shallow {
            let t = (edge - f.shallow) / (f.coast - f.shallow);
            (ocean as f32 + t * (f.lava as f32 - ocean as f32)) as i32
        } else {
            f.lava
        }
    }
    pub(crate) fn climate_depth(
        &self,
        pages: &mut Option<Box<Pages>>,
        [x, y, z]: [i32; 3],
        depth: i32,
        height: i32,
    ) -> f64 {
        // Levels.scale multiplies in float before truncating to the surface block.
        let top = (self.sample(pages, x, z, 0) as f32 * self.scale as f32) as i32;
        let (distance, span, factor) = if y <= top {
            (top.wrapping_sub(y), top.wrapping_add(depth), 1.5)
        } else {
            (y.wrapping_sub(top), height.wrapping_sub(top), -1.5)
        };
        if span <= 0 {
            return factor;
        }
        (distance as f64 / span as f64).clamp(0., 1.) * factor
    }
    fn fetch(&self, key: Key) -> Result<Chunk> {
        let slot = ((key.0 >> 4) as usize)
            .wrapping_mul(17)
            .wrapping_add((key.1 >> 4) as usize);
        let shard = &self.cache[slot % SHARDS];
        let lookup = |v: &Vec<Entry>| v.iter().find(|e| e.0 == key).map(|e| e.1.clone());
        if let Some(hit) = lookup(&*shard.lock().map_err(|_| "FTF cache lock")?) {
            return Ok(hit);
        }
        let page = (self.load)(key)?;
        let mut entries = shard.lock().map_err(|_| "FTF cache lock")?;
        if let Some(hit) = lookup(&entries) {
            return Ok(hit);
        }
        if entries.len() == WAYS {
            entries.remove(0);
        }
        entries.push((key, page.clone()));
        Ok(page)
    }
    pub(crate) fn sample(
        &self,
        pages: &mut Option<Box<Pages>>,
        x: i32,
        z: i32,
        field: usize,
    ) -> f64 {
        let pages = pages.get_or_insert_with(Box::default);
        let slot = &mut pages.0[((z >> 4 & 3) * 4 + (x >> 4 & 3)) as usize];
        let key = (x & !15, z & !15);
        if slot.as_ref().map(|e| e.0) != Some(key) {
            // All worldgen JNI entry points abort the entire job on unwind and
            // preserve an already pending Java exception. Skip the panic hook on
            // routine Java cancellation and never cache a failed read.
            let chunk = self
                .fetch(key)
                .unwrap_or_else(|why| std::panic::resume_unwind(Box::new(ReadError(why))));
            *slot = Some((key, chunk));
        }
        slot.as_ref().unwrap().1[((z & 15) * 16 + (x & 15)) as usize * FIELDS.len() + field] as f64
    }
}

#[cfg(test)]
pub(crate) fn test_cells() -> Arc<Cells> {
    Arc::new(Cells::new(512, TEST_FLUIDS, |(x, z)| {
        let mut data = [0.; LEN];
        for (i, cell) in data.chunks_exact_mut(FIELDS.len()).enumerate() {
            let (x, z) = (x + i as i32 % 16, z + i as i32 / 16);
            cell[0] = 0.25 + ((x * 13 + z * 7) & 31) as f32 / 512.;
        }
        Ok(Arc::new(data))
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::density::{Graph, Mode};
    use serde_json::json;
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[test]
    fn signed_coordinates_field_order_and_shared_cache_are_world_local() {
        let count = Arc::new(AtomicUsize::new(0));
        let loaded = count.clone();
        let cells = Cells::new(512, TEST_FLUIDS, move |(x, z)| {
            assert_eq!((x, z), (-16, 16));
            loaded.fetch_add(1, Ordering::Relaxed);
            let mut data = [0.; LEN];
            for (i, value) in data.iter_mut().enumerate() {
                *value = i as f32;
            }
            Ok(Arc::new(data))
        });
        let mut pages = None;
        assert_eq!(
            cells.sample(&mut pages, -16, 16, field("continent").unwrap()),
            1.
        );
        assert_eq!(
            cells.sample(&mut pages, -1, 31, field("sediment").unwrap()),
            (LEN - 1) as f64
        );
        assert_eq!(
            cells.sample(&mut None, -1, 16, field("erosion").unwrap()),
            183.
        );
        assert_eq!(count.load(Ordering::Relaxed), 1);
        assert_eq!(test_cells().sample(&mut None, -16, 16, 0), 0.25);
        assert!(field("other").is_err());
    }

    #[test]
    fn preset_lava_blends_ocean_and_coast_in_single_precision() {
        let cells = Cells::new(512, TEST_FLUIDS, |_| {
            let mut data = [0.; LEN];
            for (i, edge) in [0.25, 0.375, 0.5, 0.3125].into_iter().enumerate() {
                data[i * FIELDS.len() + 2] = edge;
            }
            Ok(Arc::new(data))
        });
        let mut pages = None;
        for (x, level) in [(0, -198), (1, -126), (2, -54), (3, -162)] {
            assert_eq!(cells.lava_level(&mut pages, [x, -200, 0], 63), level);
        }
        let fixed = Cells::new(
            512,
            FluidSettings {
                lava: -205,
                ..TEST_FLUIDS
            },
            |_| panic!("fixed level should not sample cells"),
        );
        assert_eq!(fixed.lava_level(&mut None, [0, -210, 0], 63), -205);
    }

    #[test]
    fn a_failed_page_is_retried() {
        let calls = AtomicUsize::new(0);
        let cells = Cells::new(1, TEST_FLUIDS, move |_| {
            if calls.fetch_add(1, Ordering::Relaxed) == 0 {
                return Err("cancelled".into());
            }
            Ok(Arc::new([1.; LEN]))
        });
        let mut pages = None;
        let err = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            cells.sample(&mut pages, 0, 0, 0)
        }))
        .unwrap_err();
        assert_eq!(err.downcast::<ReadError>().unwrap().0, "cancelled");
        assert_eq!(cells.sample(&mut pages, 0, 0, 0), 1.);
    }

    #[test]
    fn climate_depth_uses_scaled_surface_and_preserves_y_dependency() {
        let doc = json!({"settings":{"legacy_random_source":false, "noise_router":{
            "height":{"type":"freeterraforged:cell","field":"height"},
            "depth":{"type":"freeterraforged:climate_depth","world_depth":256,"world_height":512}
        }}});
        assert!(Graph::from_document(1, &doc).is_err());
        let g = Graph::with_cells(1, &doc, Some(test_cells())).unwrap();
        let depth = g.root("depth").unwrap();
        assert!(g.raw_y_independent(g.root("height").unwrap()));
        assert!(!g.raw_y_independent(depth));
        let mut s = g.raw_scratch().unwrap();
        for (y, expected) in [
            (-500, 1.5),
            (-64, 0.75),
            (128, 0.),
            (320, -0.75),
            (700, -1.5),
        ] {
            assert_eq!(g.compute(depth, [0, y, 0], Mode::Raw, &mut s), expected);
        }
    }
}
