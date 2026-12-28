//! ABI 6: separate declaration and handle namespace from
//! the noise probe. No raw Java pointer can become a world/volume handle.
use crate::{
    backend::World,
    blocks::{Palette, Volume},
    density::{Mode, Result},
};
use jni::{
    objects::{JByteBuffer, JClass, JString},
    sys::{jint, jlong, jstring},
    JNIEnv,
};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicI64, AtomicUsize, Ordering},
        Arc, Mutex, OnceLock,
    },
};
static PALETTES: OnceLock<Mutex<HashMap<i64, Palette>>> = OnceLock::new();
static WORLDS: OnceLock<Mutex<HashMap<i64, Arc<World>>>> = OnceLock::new();
static VOLUMES: OnceLock<Mutex<HashMap<i64, Arc<Mutex<NativeVolume>>>>> = OnceLock::new();
static IDS: AtomicI64 = AtomicI64::new(1);
static LIVE_VOLUMES: AtomicUsize = AtomicUsize::new(0);
struct Slot;
impl Slot {
    fn acquire() -> Result<Self> {
        LIVE_VOLUMES
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
                if n < 8 {
                    Some(n + 1)
                } else {
                    None
                }
            })
            .map(|_| Self)
            .map_err(|_| "native volume budget: release old result handles".into())
    }
}
impl Drop for Slot {
    fn drop(&mut self) {
        LIVE_VOLUMES.fetch_sub(1, Ordering::AcqRel);
    }
}
struct NativeVolume {
    owner: Arc<World>,
    volume: Volume,
    _slot: Slot,
}
fn worlds() -> &'static Mutex<HashMap<i64, Arc<World>>> {
    WORLDS.get_or_init(|| Mutex::new(HashMap::new()))
}
fn volumes() -> &'static Mutex<HashMap<i64, Arc<Mutex<NativeVolume>>>> {
    VOLUMES.get_or_init(|| Mutex::new(HashMap::new()))
}
fn world(id: i64) -> Result<Arc<World>> {
    worlds()
        .lock()
        .map_err(|_| "world registry poisoned")?
        .get(&id)
        .cloned()
        .ok_or("closed/invalid native world handle".into())
}
fn volume(id: i64) -> Result<Arc<Mutex<NativeVolume>>> {
    volumes()
        .lock()
        .map_err(|_| "volume registry poisoned")?
        .get(&id)
        .cloned()
        .ok_or("closed/invalid native volume handle".into())
}
fn fail(env: &mut JNIEnv, e: String) {
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalArgumentException", e);
    }
}
fn text(env: &mut JNIEnv, v: JString, max: usize) -> Result<String> {
    let value: String = env.get_string(&v).map_err(|e| e.to_string())?.into();
    if value.len() > max {
        return Err("native input string budget".into());
    }
    Ok(value)
}
fn output(env: &mut JNIEnv, value: Result<Value>) -> jstring {
    match value {
        Ok(v) => match env.new_string(v.to_string()) {
            Ok(s) => s.into_raw(),
            Err(e) => {
                fail(env, e.to_string());
                std::ptr::null_mut()
            }
        },
        Err(e) => {
            fail(env, e);
            std::ptr::null_mut()
        }
    }
}
fn guarded<T>(call: impl FnOnce() -> Result<T>) -> Result<T> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(call))
        .unwrap_or_else(|cause| match cause.downcast::<crate::freeterraforged_cells::ReadError>() {
            Ok(error) => Err(format!("FTF cell read failed: {}", error.0)),
            Err(_) => Err("native worldgen panicked; discard this job".into()),
        })
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_freeTerraForgedFilters(
    mut e: JNIEnv,
    _c: JClass,
    cells: JByteBuffer,
    settings: JString,
) {
    if let Err(err) = guarded(|| {
        let doc: Value =
            serde_json::from_str(&text(&mut e, settings, 16384)?).map_err(|e| e.to_string())?;
        let bytes = crate::freeterraforged_filters::byte_count(&doc)?;
        let ptr = buffer(&mut e, &cells, bytes, true)?;
        let result = crate::freeterraforged_filters::run(
            unsafe { std::slice::from_raw_parts(ptr, bytes) },
            &doc,
        )?;
        put(&mut e, &cells, &result)
    }) {
        fail(&mut e, err);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_colormaps(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    input: JString,
) {
    if let Err(err) = guarded(|| {
        let v: Value = serde_json::from_str(&text(&mut e, input, 4 * 1024 * 1024)?)
            .map_err(|e| e.to_string())?;
        let grass = serde_json::from_value(v["grass_colormap"].clone())
            .map_err(|e| format!("grass colormap: {e}"))?;
        let foliage = serde_json::from_value(v["foliage_colormap"].clone())
            .map_err(|e| format!("foliage colormap: {e}"))?;
        world(id)?.replace_colormaps(grass, foliage)
    }) {
        fail(&mut e, err);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_decorationEntropy(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    seed: jlong,
) {
    if let Err(err) = guarded(|| {
        let v = volume(id)?;
        let mut v = v.lock().map_err(|_| "volume lock")?;
        v.volume.decoration_entropy = Some(crate::random::Random::new(seed, 0));
        Ok(())
    }) {
        fail(&mut e, err);
    }
}
fn buffer(env: &mut JNIEnv, b: &JByteBuffer, bytes: usize, writable: bool) -> Result<*mut u8> {
    let size = env
        .get_direct_buffer_capacity(b)
        .map_err(|_| "native ABI requires a direct buffer")?;
    if size < bytes {
        return Err("native buffer too short".into());
    }
    if writable
        && env
            .call_method(b, "isReadOnly", "()Z", &[])
            .and_then(|v| v.z())
            .map_err(|e| e.to_string())?
    {
        return Err("native output buffer is read only".into());
    }
    env.get_direct_buffer_address(b).map_err(|e| e.to_string())
}
fn put(env: &mut JNIEnv, b: &JByteBuffer, data: &[u8]) -> Result<()> {
    let ptr = buffer(env, b, data.len(), true)?;
    if !data.is_empty() {
        unsafe {
            std::ptr::copy_nonoverlapping(data.as_ptr(), ptr, data.len());
        }
    }
    Ok(())
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_abi(
    _e: JNIEnv,
    _c: JClass,
) -> jint {
    6
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_create(
    mut e: JNIEnv,
    _c: JClass,
    seed: jlong,
    zoom: jlong,
    doc: JString,
) -> jlong {
    let result = guarded(|| {
        if worlds().lock().map_err(|_| "world lock")?.len() >= 4 {
            return Err("world handle budget exceeded".into());
        }
        let document: Value = serde_json::from_str(&text(&mut e, doc, 64 * 1024 * 1024)?)
            .map_err(|e| format!("world document: {e}"))?;
        let palette = match document.get("vss_shared_palette") {
            Some(id) => Some(PALETTES.get_or_init(|| Mutex::new(HashMap::new()))
                .lock().map_err(|_| "palette lock")?
                .get(&id.as_i64().ok_or("invalid palette handle")?)
                .cloned().ok_or("closed/invalid palette handle")?),
            None => None,
        };
        crate::java_surface::prepare(&mut e, &document)?;
        let cells = crate::freeterraforged_cells::bind(&mut e, &document)?;
        let world = Arc::new(World::with_cells(seed, zoom, document, palette, cells)?);
        let mut map = worlds().lock().map_err(|_| "world lock")?;
        if map.len() >= 4 {
            return Err("world handle budget exceeded".into());
        }
        let id = IDS.fetch_add(1, Ordering::Relaxed);
        if id <= 0 {
            return Err("handle space exhausted".into());
        }
        map.insert(id, world);
        Ok(id)
    });
    match result {
        Ok(id) => id,
        Err(err) => {
            fail(&mut e, err);
            0
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_close(
    _e: JNIEnv,
    _c: JClass,
    id: jlong,
) -> jint {
    if worlds()
        .lock()
        .ok()
        .and_then(|mut m| m.remove(&id))
        .is_some()
    {
        return 1;
    }
    i32::from(
        volumes()
            .lock()
            .ok()
            .and_then(|mut m| m.remove(&id))
            .is_some(),
    )
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_describe(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
) -> jstring {
    let result = guarded(|| {
        if let Ok(w) = world(id) {
            Ok(
                json!({"kind":"world","abi":6,"min_y":w.terrain.min_y,"height":w.terrain.height,"states":World::state_table(&w.palette),"biome_names":w.biome_names(),"phases":["density","base_columns","surface_rules","biome_colors","configured_feature_subset","approximate_preview"],"complete_worldgen":false,"regional_display":!w.terrain.graph.requires_complete_column_order(),"terrablender_routing":w.uses_terrablender_routing(),"signed_sqrt":w.terrain.graph.uses_signed_sqrt()}),
            )
        } else {
            let v = volume(id)?;
            let v = v.lock().map_err(|_| "volume lock")?;
            Ok(
                json!({"kind":"volume","origin":v.volume.origin,"size":v.volume.size,"states":World::state_table(&v.volume.palette)}),
            )
        }
    });
    output(&mut e, result)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_support(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    value: JString,
    placed: jint,
) -> jstring {
    let result = guarded(|| {
        let w = world(id)?;
        let value: Value =
            serde_json::from_str(&text(&mut e, value, 1024 * 1024)?).map_err(|e| e.to_string())?;
        let mut palette = w.palette.clone();
        let compiled = if placed != 0 {
            crate::vegetation::Placed::compile(&value, &w.document, &mut palette).map(|_| ())
        } else {
            crate::vegetation::Feature::compile(&value, &w.document, &mut palette).map(|_| ())
        };
        Ok(match compiled {
            Err(reason) => json!({"supported":false,"transactional":false,"reason":reason}),
            Ok(()) => match w.support(&value, placed != 0) {
                Ok(()) => json!({"supported":true,"transactional":true}),
                Err(reason) => json!({"supported":false,"transactional":true,"reason":reason}),
            },
        })
    });
    output(&mut e, result)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_density(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    name: JString,
    points: JByteBuffer,
    out: JByteBuffer,
    count: jint,
) -> jint {
    let result = guarded(|| {
        if !(0..=65536).contains(&count) {
            return Err("density count out of range".into());
        }
        let w = world(id)?;
        let name = text(&mut e, name, 1024)?;
        let root = w.terrain.graph.root(&name)?;
        let input = buffer(&mut e, &points, count as usize * 12, false)?;
        buffer(&mut e, &out, count as usize * 8, true)?;
        let input = if count == 0 {
            &[][..]
        } else {
            unsafe { std::slice::from_raw_parts(input, count as usize * 12) }
        };
        let mut data = Vec::with_capacity(count as usize * 8);
        let mut scratch =
            w.terrain
                .graph
                .scratch(0, 0, w.terrain.cell_width, w.terrain.cell_height)?;
        for row in input.chunks_exact(12) {
            let p = std::array::from_fn(|i| {
                i32::from_le_bytes(row[i * 4..i * 4 + 4].try_into().unwrap())
            });
            if p[0].abs_diff(0) > 30_000_000
                || p[2].abs_diff(0) > 30_000_000
                || p[1].abs_diff(0) > 4096
            {
                return Err("density position outside range".into());
            }
            data.extend_from_slice(
                &w.terrain
                    .graph
                    .compute(root, p, Mode::Raw, &mut scratch)
                    .to_le_bytes(),
            );
        }
        put(&mut e, &out, &data)?;
        Ok(count)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_columns(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    points: JByteBuffer,
    out: JByteBuffer,
    count: jint,
) -> jint {
    let result = guarded(|| {
        if !(0..=64).contains(&count) {
            return Err("column batch count out of range".into());
        }
        let w = world(id)?;
        let stride = 16 + w.terrain.height as usize * 4;
        let input = buffer(&mut e, &points, count as usize * 8, false)?;
        buffer(&mut e, &out, count as usize * stride, true)?;
        let input = if count == 0 {
            &[][..]
        } else {
            unsafe { std::slice::from_raw_parts(input, count as usize * 8) }
        };
        let mut data = Vec::with_capacity(count as usize * stride);
        for row in input.chunks_exact(8) {
            let x = i32::from_le_bytes(row[..4].try_into().unwrap());
            let z = i32::from_le_bytes(row[4..].try_into().unwrap());
            let col = w.terrain.base_column(x, z)?;
            for v in [
                col.surface_height,
                col.ocean_floor,
                col.fluid_height.unwrap_or(i32::MIN),
                w.terrain.height,
            ] {
                data.extend_from_slice(&v.to_le_bytes());
            }
            for block in col.blocks {
                data.extend_from_slice(&w.base_ids[block as usize].to_le_bytes());
            }
        }
        put(&mut e, &out, &data)?;
        Ok(count)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}
/// Optional, surface-only ABI. Cancellation never publishes a partial region.
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_exteriorRegion(
    mut e: JNIEnv, _c: JClass, id: jlong, x: jint, z: jint, chunks: jint, current: jni::objects::JObject,
) -> jni::sys::jbyteArray {
    let result = guarded(|| {
        let w = world(id)?;
        let Some(mut bytes) = w.terrain.exterior_region(x, z, chunks as usize, || {
            w.check_active()?;
            e.call_method(&current, "getAsBoolean", "()Z", &[])
                .and_then(|v| v.z()).map_err(|err| err.to_string())
        })? else { return Ok(std::ptr::null_mut()); };
        w.check_active()?;
        for (slot, state) in bytes[..40].chunks_exact_mut(4).zip(w.base_ids) {
            slot.copy_from_slice(&state.to_le_bytes());
        }
        e.byte_array_from_slice(&bytes).map(|a| a.into_raw()).map_err(|err| err.to_string())
    });
    match result {
        Ok(array) => array,
        Err(err) => { fail(&mut e, err); std::ptr::null_mut() }
    }
}

/// A complete raw chunk shares NoiseChunk cells and aquifer context. No surface rules.
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_rawChunk(
    mut e: JNIEnv, _c: JClass, id: jlong, chunk_x: jint, chunk_z: jint, out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        let w = world(id)?;
        w.check_active()?;
        if !(-1_874_999..=1_874_999).contains(&chunk_x) || !(-1_874_999..=1_874_999).contains(&chunk_z) {
            return Err("raw chunk coordinates out of range".into());
        }
        let height=w.terrain.height as usize;
        buffer(&mut e,&out,256*height*4,true)?;
        let (x0,z0)=(chunk_x*16,chunk_z*16);
        let mut data=vec![0u8;256*height*4];
        let mut job=w.terrain.job(x0,z0,false)?;
        job.fill_chunk(x0,z0,|x,y,z,block| {
            let at=(((x-x0) as usize*16+(z-z0) as usize)*height+(y-w.terrain.min_y) as usize)*4;
            data[at..at+4].copy_from_slice(&w.base_ids[block as usize].to_le_bytes());
        });
        w.check_active()?;
        put(&mut e,&out,&data)?;
        Ok(256)
    });
    match result { Ok(n)=>n,Err(err)=>{fail(&mut e,err);-1} }
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_exteriorFootprint(
    mut e: JNIEnv, _c: JClass, id: jlong, x: jint, z: jint, step: jint,
    bottom: jint, top: jint, out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        let w = world(id)?;
        w.check_active()?;
        if bottom < w.terrain.min_y || top > w.terrain.min_y + w.terrain.height || bottom >= top {
            return Err("exterior footprint height bounds".into());
        }
        buffer(&mut e, &out, (top - bottom) as usize, true)?;
        // Nonstandard default-air worlds need the original state-ID mapping,
        // including ore replacements. Java keeps that exact fallback.
        if w.palette.is_air(w.base_ids[crate::terrain::Substance::Default as usize]) { return Ok(-2); }
        match w.terrain.exterior_footprint(x, z, step, bottom, top)? {
            Some(data) => { w.check_active()?; put(&mut e, &out, &data)?; Ok(data.len() as jint) }
            None => Ok(0),
        }
    });
    match result { Ok(n) => n, Err(err) => { fail(&mut e, err); -1 } }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_exteriorFootprints(
    mut e: JNIEnv, _c: JClass, id: jlong, input: JByteBuffer, out: JByteBuffer, count: jint,
) -> jint {
    let result = guarded(|| {
        if !(2..=8).contains(&count) { return Err("exterior batch count".into()); }
        let w = world(id)?;
        w.check_active()?;
        let stride = 4 + w.terrain.height as usize;
        let ptr = buffer(&mut e, &input, count as usize * 20, false)?;
        buffer(&mut e, &out, count as usize * stride, true)?;
        let bytes = unsafe { std::slice::from_raw_parts(ptr, count as usize * 20) };
        let requests: Vec<_> = bytes.chunks_exact(20).map(|row| {
            let integer = |offset| i32::from_le_bytes(row[offset..offset + 4].try_into().unwrap());
            (integer(0), integer(4), integer(8), integer(12), integer(16))
        }).collect();
        if w.palette.is_air(w.base_ids[crate::terrain::Substance::Default as usize]) { return Ok(-2); }
        let Some(footprints) = w.terrain.exterior_footprints(&requests)? else { return Ok(-2); };
        w.check_active()?;
        let mut data = vec![0; count as usize * stride];
        for (index, result) in footprints.into_iter().enumerate() {
            let start = index * stride;
            match result {
                Some(mask) => {
                    data[start..start + 4].copy_from_slice(&(mask.len() as i32).to_le_bytes());
                    data[start + 4..start + 4 + mask.len()].copy_from_slice(&mask);
                }
                None => data[start..start + 4].copy_from_slice(&0_i32.to_le_bytes()),
            }
        }
        put(&mut e, &out, &data)?;
        Ok(count)
    });
    match result { Ok(n) => n, Err(err) => { fail(&mut e, err); -1 } }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_interiorColumns(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    points: JByteBuffer,
    out: JByteBuffer,
    count: jint,
) -> jint {
    let result = guarded(|| {
        if !(0..=64).contains(&count) {
            return Err("column batch count out of range".into());
        }
        let w = world(id)?;
        let stride = 16 + w.terrain.height as usize * 4;
        let input = buffer(&mut e, &points, count as usize * 8, false)?;
        buffer(&mut e, &out, count as usize * stride, true)?;
        let input = if count == 0 {
            &[][..]
        } else {
            unsafe { std::slice::from_raw_parts(input, count as usize * 8) }
        };
        let mut data = Vec::with_capacity(count as usize * stride);
        for row in input.chunks_exact(8) {
            let x = i32::from_le_bytes(row[..4].try_into().unwrap());
            let z = i32::from_le_bytes(row[4..].try_into().unwrap());
            let col = w.interior_column(x, z)?;
            let mut surface = w.terrain.min_y;
            let mut floor = w.terrain.min_y;
            let mut fluid = i32::MIN;
            for (i, &block) in col.iter().enumerate() {
                if w.palette.is_air(block) { continue; }
                let top = w.terrain.min_y + i as i32 + 1;
                surface = top;
                if w.palette.fluid(block) { fluid = top; } else { floor = top; }
            }
            for v in [
                surface,
                floor,
                fluid,
                w.terrain.height,
            ] {
                data.extend_from_slice(&v.to_le_bytes());
            }
            for block in col.iter() {
                data.extend_from_slice(&block.to_le_bytes());
            }
        }
        put(&mut e, &out, &data)?;
        Ok(count)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_surfaceRegion(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    x: jint,
    z: jint,
    side: jint,
) -> jlong {
    let result = guarded(|| {
        let slot = Slot::acquire()?;
        let owner = world(id)?;
        let volume = owner.surface_region(x, z, side)?;
        let handle = IDS.fetch_add(1, Ordering::Relaxed);
        if handle <= 0 {
            return Err("handle space exhausted".into());
        }
        volumes().lock().map_err(|_| "volume lock")?.insert(
            handle,
            Arc::new(Mutex::new(NativeVolume {
                owner,
                volume,
                _slot: slot,
            })),
        );
        Ok(handle)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            0
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_readVolume(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        let v = volume(id)?;
        let mut v = v.lock().map_err(|_| "volume lock")?;
        // This entry point exports the raw block array, so a sparse proxy
        // volume must be expanded first. Everything else reads through `get`,
        // which computes proxy cells on demand.
        v.volume.materialize()?;
        let bytes = v.volume.blocks.len() * 4;
        let ptr = buffer(&mut e, &out, bytes, true)?;
        for (i, id) in v.volume.blocks.iter().enumerate() {
            unsafe {
                std::ptr::copy_nonoverlapping(id.to_le_bytes().as_ptr(), ptr.add(i * 4), 4);
            }
        }
        Ok(v.volume.blocks.len() as i32)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_feature(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    value: JString,
    seed: jlong,
    x: jint,
    y: jint,
    z: jint,
) -> jstring {
    let result = guarded(|| {
        let value: Value =
            serde_json::from_str(&text(&mut e, value, 1024 * 1024)?).map_err(|e| e.to_string())?;
        let v = volume(id)?;
        let mut v = v.lock().map_err(|_| "volume lock")?;
        if x.abs_diff(0) > 30_000_000 || z.abs_diff(0) > 30_000_000 || y.abs_diff(0) > 4096 {
            return Err("feature origin outside range".into());
        }
        let owner = v.owner.clone();
        let (placed, after) = owner.feature(&mut v.volume, &value, seed, [x, y, z])?;
        Ok(json!({"placed":placed,"after":after.to_string()}))
    });
    output(&mut e, result)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_colors(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    x: jint,
    y: jint,
    z: jint,
) -> jstring {
    let result = guarded(|| {
        if x.abs_diff(0) > 30_000_000 || z.abs_diff(0) > 30_000_000 || y.abs_diff(0) > 4096 {
            return Err("color position outside range".into());
        }
        Ok(json!(world(id)?.colors_at([x, y, z])?))
    });
    output(&mut e, result)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_createVolume(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    x: jint,
    y: jint,
    z: jint,
    width: jint,
    height: jint,
    depth: jint,
    blocks: JByteBuffer,
) -> jlong {
    let result = guarded(|| {
        let slot = Slot::acquire()?;
        let owner = world(id)?;
        if width <= 0
            || depth <= 0
            || y != owner.terrain.min_y
            || height != owner.terrain.height
            || x.abs_diff(0) > 29_999_744
            || z.abs_diff(0) > 29_999_744
        {
            return Err("invalid volume bounds/build height".into());
        }
        let mut volume = Volume::new(
            [x, y, z],
            [width as usize, height as usize, depth as usize],
            owner.palette.clone(),
        )?;
        let bytes = volume.blocks.len() * 4;
        let ptr = buffer(&mut e, &blocks, bytes, false)?;
        let input = unsafe { std::slice::from_raw_parts(ptr, bytes) };
        for (i, row) in input.chunks_exact(4).enumerate() {
            let id = u32::from_le_bytes(row.try_into().unwrap());
            if id as usize >= volume.palette.states.len() {
                return Err("input references an invalid state ID".into());
            }
            volume.blocks[i] = id;
        }
        let handle = IDS.fetch_add(1, Ordering::Relaxed);
        if handle <= 0 {
            return Err("handle space exhausted".into());
        }
        volumes().lock().map_err(|_| "volume lock")?.insert(
            handle,
            Arc::new(Mutex::new(NativeVolume {
                owner,
                volume,
                _slot: slot,
            })),
        );
        Ok(handle)
    });
    match result {
        Ok(id) => id,
        Err(err) => {
            fail(&mut e, err);
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_schedule(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
) -> jstring {
    let result = guarded(|| {
        let w = world(id)?;
        let s = w.schedule.as_ref().ok_or("missing decoration schedule")?;
        Ok(json!(s.steps))
    });
    output(&mut e, result)
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_placedFeature(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    name: JString,
    chunk_x: jint,
    chunk_z: jint,
    index: jint,
    step: jint,
) -> jstring {
    let result = guarded(|| {
        let name = text(&mut e, name, 32768)?;
        let v = volume(id)?;
        let mut v = v.lock().map_err(|_| "volume lock")?;
        let owner = v.owner.clone();
        let (placed, after) = owner.placed(&mut v.volume, &name, chunk_x, chunk_z, index, step)?;
        Ok(json!({"placed":placed,"after":after.to_string()}))
    });
    output(&mut e, result)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_surfaceColumns(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    x: jint,
    z: jint,
    out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        buffer(&mut e, &out, 256 * 40, true)?;
        let w = world(id)?;
        let rows = w.surface_columns(x, z)?;
        let mut bytes = Vec::with_capacity(256 * 40);
        for row in rows.iter() {
            for n in row.values {
                bytes.extend(n.to_le_bytes());
            }
        }
        put(&mut e, &out, &bytes)?;
        Ok(256)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_surfacePoints(
    e: JNIEnv,
    _c: JClass,
    id: jlong,
    input: JByteBuffer,
    out: JByteBuffer,
    count: jint,
) -> jint {
    surface_points_jni(e, id, input, out, count, 0)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_previewPoints(
    e: JNIEnv,
    _c: JClass,
    id: jlong,
    input: JByteBuffer,
    out: JByteBuffer,
    count: jint,
) -> jint {
    surface_points_jni(e, id, input, out, count, 1)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_previewHeightPoints(
    e: JNIEnv, _c: JClass, id: jlong, input: JByteBuffer, out: JByteBuffer, count: jint,
) -> jint { surface_points_jni(e, id, input, out, count, 4) }
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_displayHeightPoints(
    e: JNIEnv, _c: JClass, id: jlong, input: JByteBuffer, out: JByteBuffer, count: jint,
) -> jint { surface_points_jni(e,id,input,out,count,5) }
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_displayPoints(
    e: JNIEnv, _c: JClass, id: jlong, input: JByteBuffer, out: JByteBuffer, count: jint,
) -> jint { surface_points_jni(e,id,input,out,count,2) }
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_displayGrid(
    mut e: JNIEnv, _c: JClass, id: jlong, x: jint, z: jint, step: jint, missing: jlong, out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        buffer(&mut e, &out, 64 * 40, true)?;
        let columns = world(id)?.display_grid(x, z, step, missing as u64)?;
        let mut bytes = Vec::with_capacity(64 * 40);
        for column in columns { for n in column.values { bytes.extend(n.to_le_bytes()); } }
        put(&mut e, &out, &bytes)?;
        Ok(64)
    });
    match result { Ok(n) => n, Err(err) => { fail(&mut e, err); -1 } }
}
fn surface_points_jni(mut e: JNIEnv, id: jlong, input: JByteBuffer, out: JByteBuffer,
    count: jint, mode: u8) -> jint {
    let result = guarded(|| {
        if !(0..=64).contains(&count) {
            return Err("surface batch count".into());
        }
        let stride = if matches!(mode, 4 | 5) { 12 } else { 8 };
        let len = count as usize * stride;
        let ptr = buffer(&mut e, &input, len, false)?;
        buffer(&mut e, &out, count as usize * 40, true)?;
        let bytes = unsafe { std::slice::from_raw_parts(ptr, len) };
        let mut points = Vec::with_capacity(count as usize);
        let mut heights = [0; 64];
        for (i, row) in bytes.chunks_exact(stride).enumerate() {
            let x = i32::from_le_bytes(row[..4].try_into().unwrap());
            let z = i32::from_le_bytes(row[4..8].try_into().unwrap());
            if stride == 12 { heights[i] = i32::from_le_bytes(row[8..].try_into().unwrap()); }
            if x.abs_diff(0) > 29999990 || z.abs_diff(0) > 29999990 {
                return Err("surface batch coordinates".into());
            }
            points.push((x, z));
        }
        let w = world(id)?;
        let mut result = Vec::with_capacity(count as usize * 40);
        let columns = match mode {1=>w.preview_points(&points)?,2=>w.display_points(&points)?,
            3=>w.decoration_points(&points,true)?,
            5=>w.display_with_heights(&points, &heights[..points.len()])?,
            4=>w.preview_with_heights(&points, Some(&heights[..points.len()]))?,
            _=>w.surface_points(&points)?};
        for column in columns {
            for n in column.values {
                result.extend(n.to_le_bytes());
            }
        }
        put(&mut e, &out, &result)?;
        Ok(count)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_decorationPoints(
    e: JNIEnv, _c: JClass, id: jlong, input: JByteBuffer, out: JByteBuffer, count: jint,
) -> jint { surface_points_jni(e,id,input,out,count,3) }
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_decorationQueryStats(
    mut e: JNIEnv, _c: JClass, id: jlong,
) -> jstring {
    let result = guarded(|| {
        let w = world(id)?;
        let s=w.decoration_query_stats();
        let d = w.display_query_stats();
        Ok(json!({"pages":s[0],"columns":s[1],"cached":s[2],"queryMs":s[3]/1_000_000,
            "displayRequested":d[0],"displayCached":d[1],"adaptiveGrids":d[2],"displayFallback":d[3],"displayEvictions":d[4],"displayDensityColumns":d[5]}))
    });
    output(&mut e,result)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_surfaceProxy(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    x: jint,
    z: jint,
) -> jlong {
    let result = guarded(|| {
        let slot = Slot::acquire()?;
        let owner = world(id)?;
        let volume = owner.lazy_surface_proxy(x, z)?;
        let handle = IDS.fetch_add(1, Ordering::Relaxed);
        if handle <= 0 {
            return Err("handle space exhausted".into());
        }
        volumes().lock().map_err(|_| "volume lock")?.insert(
            handle,
            Arc::new(Mutex::new(NativeVolume {
                owner,
                volume,
                _slot: slot,
            })),
        );
        Ok(handle)
    });
    match result {
        Ok(id) => id,
        Err(err) => {
            fail(&mut e, err);
            0
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_decorationProxy(
    mut e: JNIEnv, _c: JClass, id: jlong, x: jint, z: jint, display: jint,
) -> jlong {
    let result = guarded(|| {
        if !(0..=2).contains(&display) { return Err("invalid decoration policy".into()); }
        let slot = Slot::acquire()?;
        let owner = world(id)?;
        let volume = if display == 2 { owner.interior_proxy(x, z)? } else { owner.decoration_proxy(x, z, display == 1)? };
        let handle = IDS.fetch_add(1, Ordering::Relaxed);
        if handle <= 0 { return Err("handle space exhausted".into()); }
        volumes().lock().map_err(|_| "volume lock")?.insert(handle,
            Arc::new(Mutex::new(NativeVolume { owner, volume, _slot: slot })));
        Ok(handle)
    });
    match result { Ok(id) => id, Err(err) => { fail(&mut e, err); 0 } }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_applyEdits(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    input: JByteBuffer,
    count: jint,
) -> jint {
    let result = guarded(|| {
        if !(0..=262144).contains(&count) {
            return Err("edit count budget".into());
        }
        let ptr = buffer(&mut e, &input, count as usize * 16, false)?;
        let bytes = unsafe { std::slice::from_raw_parts(ptr, count as usize * 16) };
        let v = volume(id)?;
        let mut v = v.lock().map_err(|_| "volume lock")?;
        let mut edits = Vec::with_capacity(count as usize);
        for row in bytes.chunks_exact(16) {
            let n: [i32; 4] = std::array::from_fn(|i| {
                i32::from_le_bytes(row[i * 4..i * 4 + 4].try_into().unwrap())
            });
            if n[3] < 0
                || n[3] as usize >= v.volume.palette.states.len()
                || (0..3).any(|i| {
                    n[i] < v.volume.origin[i]
                        || n[i] >= v.volume.origin[i] + v.volume.size[i] as i32
                })
                || v.volume
                    .write_bounds
                    .is_some_and(|(min, max)| (0..3).any(|i| n[i] < min[i] || n[i] >= max[i]))
            {
                return Err(format!("edit outside volume/state table: xyz={:?}, state={}, states={}, origin={:?}, size={:?}, write_bounds={:?}",
                    &n[..3], n[3], v.volume.palette.states.len(), v.volume.origin, v.volume.size, v.volume.write_bounds));
            }
            edits.push(n);
        }
        // All inputs have been validated. Imported Java edits are already
        // published in the caller and must not be sent back as new output.
        for n in edits {
            v.volume.set([n[0], n[1], n[2]], n[3] as u32);
        }
        Ok(count)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_readEdits(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        let v = volume(id)?;
        let mut v = v.lock().map_err(|_| "volume lock")?;
        let bytes = v
            .volume
            .published
            .len()
            .checked_mul(16)
            .ok_or("edit output overflow")?;
        let ptr = buffer(&mut e, &out, bytes, true)?;
        for (entry, (&index, &id)) in v.volume.published.iter().enumerate() {
            let p = [
                v.volume.origin[0] + (index / (v.volume.size[1] * v.volume.size[2])) as i32,
                v.volume.origin[1] + (index % v.volume.size[1]) as i32,
                v.volume.origin[2] + (index / v.volume.size[1] % v.volume.size[2]) as i32,
                id as i32,
            ];
            for (j, n) in p.into_iter().enumerate() {
                unsafe {
                    std::ptr::copy_nonoverlapping(
                        n.to_le_bytes().as_ptr(),
                        ptr.add(entry * 16 + j * 4),
                        4,
                    );
                }
            }
        }
        let count = v.volume.published.len() as i32;
        v.volume.published.clear();
        Ok(count)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_cancel(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
) {
    if let Err(err) = guarded(|| {
        world(id)?.cancel();
        Ok(())
    }) {
        fail(&mut e, err);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_tints(
    mut e: JNIEnv,
    _c: JClass,
    id: jlong,
    x: jint,
    y: jint,
    z: jint,
    out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        buffer(&mut e, &out, 12, true)?;
        if x.abs_diff(0) > 29999990 || z.abs_diff(0) > 29999990 || y.abs_diff(0) > 2000000 {
            return Err("tint coordinates".into());
        }
        let w = world(id)?;
        w.check_active()?;
        let colors = w.colors_at([x, y, z])?;
        let mut bytes = Vec::with_capacity(12);
        for c in colors {
            bytes.extend(c.to_le_bytes());
        }
        put(&mut e, &out, &bytes)?;
        Ok(3)
    });
    match result {
        Ok(n) => n,
        Err(err) => {
            fail(&mut e, err);
            -1
        }
    }
}

/// Additive ABI 6 sidecar; the existing ten-int surface records stay unchanged.
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_biomeIndices(
    mut e: JNIEnv, _c: JClass, id: jlong, input: JByteBuffer, out: JByteBuffer, count: jint,
) -> jint {
    let result = guarded(|| {
        if !(0..=256).contains(&count) { return Err("biome batch count".into()); }
        let ptr = buffer(&mut e, &input, count as usize * 12, false)?;
        buffer(&mut e, &out, count as usize * 4, true)?;
        let bytes = unsafe { std::slice::from_raw_parts(ptr, count as usize * 12) };
        let w = world(id)?;
        w.check_active()?;
        let mut result = Vec::with_capacity(count as usize * 4);
        for row in bytes.chunks_exact(12) {
            let q = std::array::from_fn(|i| i32::from_le_bytes(row[i*4..i*4+4].try_into().unwrap()));
            if q[0].abs_diff(0) > 7_500_000 || q[2].abs_diff(0) > 7_500_000
                || q[1].abs_diff(0) > 500_000 {
                return Err("biome quart coordinates".into());
            }
            result.extend(w.noise_biome_index(q)?.to_le_bytes());
        }
        // Commit only after the complete batch succeeds, including aliased buffers.
        put(&mut e, &out, &result)?;
        Ok(count)
    });
    match result { Ok(n) => n, Err(err) => { fail(&mut e, err); -1 } }
}

/// Session-owned immutable palette. Worlds retain an Arc snapshot after this handle is closed.
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_openPalette(
    mut e: JNIEnv, _c: JClass, doc: JString,
) -> jlong {
    let result = guarded(|| {
        let document: Value = serde_json::from_str(&text(&mut e, doc, 128 * 1024 * 1024)?).map_err(|e| e.to_string())?;
        let palette = Palette::from_compact(&document)?;
        let mut map = PALETTES.get_or_init(|| Mutex::new(HashMap::new())).lock().map_err(|_| "palette lock")?;
        if map.len() >= 4 { return Err("palette handle budget exceeded".into()); }
        let id = IDS.fetch_add(1, Ordering::Relaxed);
        if id <= 0 { return Err("handle space exhausted".into()); }
        map.insert(id, palette);
        Ok(id)
    });
    match result { Ok(id) => id, Err(err) => { fail(&mut e, err); 0 } }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_closePalette(
    _e: JNIEnv, _c: JClass, id: jlong,
) {
    if let Ok(mut map) = PALETTES.get_or_init(|| Mutex::new(HashMap::new())).lock() { map.remove(&id); }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_describeCompact(
    mut e: JNIEnv, _c: JClass, id: jlong,
) -> jstring {
    output(&mut e, guarded(|| {
        let w = world(id)?;
        let mut description = w.palette.compact_mapping();
        // Compact and full descriptions share the bounds of every native column row.
        description["min_y"] = json!(w.terrain.min_y);
        description["height"] = json!(w.terrain.height);
        description["regional_display"] = json!(!w.terrain.graph.requires_complete_column_order());
        description["terrablender_routing"] = json!(w.uses_terrablender_routing());
        description["signed_sqrt"] = json!(w.terrain.graph.uses_signed_sqrt());
        description["biome_names"] = json!(w.biome_names());
        Ok(description)
    }))
}

// Read-only copies of already computed Raw climate inputs; a miss never starts generation.
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_horizontalLookup(
    mut e: JNIEnv, _c: JClass, id: jlong, input: JByteBuffer, out: JByteBuffer, count: jint,
) -> jint {
    let result = guarded(|| {
        if !(0..=16).contains(&count) { return Err("horizontal batch count".into()); }
        let w = world(id)?; w.check_active()?;
        let p = buffer(&mut e, &input, count as usize * 8, false)?;
        buffer(&mut e, &out, count as usize * 56, true)?;
        let bytes = unsafe { std::slice::from_raw_parts(p, count as usize * 8) };
        let points: Vec<_> = bytes.chunks_exact(8).map(|r| (i32::from_le_bytes(r[0..4].try_into().unwrap()),
            i32::from_le_bytes(r[4..8].try_into().unwrap()))).collect();
        put(&mut e, &out, &w.terrain.graph.horizontal_lookup(&points))?;
        Ok(count)
    });
    match result { Ok(n) => n, Err(err) => { fail(&mut e,err); -1 } }
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_horizontalDescriptor(
    mut e: JNIEnv, _c: JClass, id: jlong,
) -> jstring {
    let result = guarded(|| { let w = world(id)?; w.check_active()?; Ok(w.terrain.graph.horizontal_descriptor()) });
    output(&mut e,result)
}
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_horizontalStats(
    mut e: JNIEnv, _c: JClass, id: jlong,
) -> jstring {
    let result = guarded(|| Ok(world(id)?.terrain.graph.horizontal_stats())); output(&mut e,result)
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_possibleBiomes(
    mut e: JNIEnv, _c: JClass, id: jlong, min_x: jint, min_z: jint,
    max_x: jint, max_z: jint, out: JByteBuffer,
) -> jint {
    let result = guarded(|| {
        let w = world(id)?;
        let Some(indices) = w.possible_biomes(min_x,min_z,max_x,max_z)? else { return Ok(-1); };
        let mut bytes=Vec::with_capacity(indices.len()*4);
        for &index in &indices { bytes.extend(index.to_le_bytes()); }
        put(&mut e,&out,&bytes)?;
        Ok(indices.len() as jint)
    });
    match result { Ok(n) => n, Err(err) => { fail(&mut e,err); -1 } }
}


/// Production placement keeps the same transaction/random stream and skips JSON serialization.
#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_RustWorldgenBackend_placedFeatureStatus(
    mut e: JNIEnv, _c: JClass, id: jlong, name: JString,
    chunk_x: jint, chunk_z: jint, index: jint, step: jint,
) -> jint {
    let result = guarded(|| {
        let name = text(&mut e, name, 32768)?;
        let v = volume(id)?;
        let mut v = v.lock().map_err(|_| "volume lock")?;
        let owner = v.owner.clone();
        let (placed, _) = owner.placed(&mut v.volume, &name, chunk_x, chunk_z, index, step)?;
        Ok(i32::from(placed))
    });
    match result { Ok(status) => status, Err(err) => { fail(&mut e, err); -1 } }
}
