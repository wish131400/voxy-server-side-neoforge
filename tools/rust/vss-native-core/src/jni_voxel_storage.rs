use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{JByteArray, JClass, JIntArray, JObject, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jobjectArray, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use rusqlite::{params, params_from_iter, Connection, OpenFlags, TransactionBehavior};

const HEADER_BYTES: usize = 36;
const HEADER_BATCH_SIZE: usize = 128;
const UPSERT: &str = "INSERT INTO tiles (lod,x,z,header,payload) VALUES (?,?,?,?,?)
    ON CONFLICT(lod,x,z) DO UPDATE SET header=excluded.header,payload=excluded.payload";
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
type Database = Arc<Mutex<Connection>>;

static DATABASES: OnceLock<Mutex<HashMap<jlong, Database>>> = OnceLock::new();
static NEXT_DATABASE: AtomicI64 = AtomicI64::new(1);

fn databases() -> &'static Mutex<HashMap<jlong, Database>> {
    DATABASES.get_or_init(|| Mutex::new(HashMap::new()))
}

fn with_database<T>(id: jlong, operation: impl FnOnce(&mut Connection) -> Result<T>) -> Result<T> {
    let database = databases()
        .lock()
        .map_err(|_| "voxel database registry poisoned")?
        .get(&id)
        .cloned()
        .ok_or("invalid voxel database handle")?;
    let mut connection = database
        .lock()
        .map_err(|_| "voxel database connection poisoned")?;
    operation(&mut connection)
}

fn guarded<T: Default>(env: &mut JNIEnv, operation: impl FnOnce(&mut JNIEnv) -> Result<T>) -> T {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| operation(env)));
    let message = match result {
        Ok(Ok(value)) => return value,
        Ok(Err(error)) => error.to_string(),
        Err(_) => "native voxel database operation panicked".into(),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/io/IOException", message);
    }
    T::default()
}

fn open(path: &Path, writable: bool) -> Result<Connection> {
    // The read connection needs access to SQLite's WAL shared-memory files.
    let mut flags = OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    if writable {
        flags |= OpenFlags::SQLITE_OPEN_CREATE;
    }
    let connection = Connection::open_with_flags(path, flags)?;
    connection.busy_timeout(std::time::Duration::from_millis(100))?;
    if writable {
        connection.pragma_update(None, "auto_vacuum", "INCREMENTAL")?;
        let mode: String =
            connection.query_row("PRAGMA journal_mode = WAL", [], |row| row.get(0))?;
        if mode != "wal" {
            return Err("voxel database requires WAL".into());
        }
        connection.execute_batch(
            "PRAGMA synchronous = NORMAL;
             PRAGMA journal_size_limit = 8388608;
             CREATE TABLE IF NOT EXISTS tiles (
                 lod INTEGER NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL,
                 header BLOB NOT NULL, payload BLOB NOT NULL,
                 PRIMARY KEY (lod, x, z)
             );",
        )?;
    } else {
        connection.pragma_update(None, "query_only", true)?;
    }
    Ok(connection)
}

fn packed_keys(env: &JNIEnv, keys: &JIntArray, max_keys: usize) -> Result<Vec<jint>> {
    let length = env.get_array_length(keys)? as usize;
    if length % 3 != 0 || length / 3 > max_keys {
        return Err("invalid voxel key batch size".into());
    }
    let mut packed = vec![0; length];
    env.get_int_array_region(keys, 0, &mut packed)?;
    Ok(packed)
}

fn header_query() -> &'static str {
    static SQL: OnceLock<String> = OnceLock::new();
    SQL.get_or_init(|| {
        let values = (0..HEADER_BATCH_SIZE)
            .map(|index| format!("({index},?,?,?)"))
            .collect::<Vec<_>>()
            .join(",");
        format!(
            "WITH wanted(ordinal,lod,x,z) AS (VALUES {values})
             SELECT w.ordinal, CASE WHEN typeof(t.header) = 'blob' AND length(t.header) = {HEADER_BYTES} THEN t.header END
             FROM wanted w CROSS JOIN tiles t ON t.lod = w.lod AND t.x = w.x AND t.z = w.z"
        )
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_PredictionVoxelStorage_openDatabase(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    writable: jboolean,
) -> jlong {
    guarded(&mut env, |env| {
        let path: String = env.get_string(&path)?.into();
        let connection = open(Path::new(&path), writable != JNI_FALSE)?;
        let id = NEXT_DATABASE.fetch_add(1, Ordering::Relaxed);
        databases()
            .lock()
            .map_err(|_| "voxel database registry poisoned")?
            .insert(id, Arc::new(Mutex::new(connection)));
        Ok(id)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_PredictionVoxelStorage_readHeaders(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
    keys: JIntArray,
) -> jobjectArray {
    guarded(&mut env, |env| {
        let keys = packed_keys(env, &keys, HEADER_BATCH_SIZE)?;
        // Keep the statement shape fixed. NULL keys never join the primary index.
        let mut parameters = [None; HEADER_BATCH_SIZE * 3];
        for (slot, value) in parameters.iter_mut().zip(&keys) {
            *slot = Some(*value);
        }
        let headers = env.new_object_array((keys.len() / 3) as jint, "[B", JObject::null())?;
        with_database(id, |connection| {
            let mut statement = connection.prepare_cached(header_query())?;
            let mut rows = statement.query(params_from_iter(parameters))?;
            while let Some(row) = rows.next()? {
                // Null array entries are misses. Empty byte arrays shadow legacy data
                // when the database row exists with an invalid header.
                let bytes = row.get_ref(1)?.as_blob_or_null()?.unwrap_or_default();
                let header = env.auto_local(env.byte_array_from_slice(bytes)?);
                env.set_object_array_element(&headers, row.get::<_, jint>(0)?, &header)?;
            }
            Ok(headers.into_raw())
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_PredictionVoxelStorage_readPayload(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
    lod: jint,
    x: jint,
    z: jint,
    max_bytes: jint,
) -> jbyteArray {
    guarded(&mut env, |env| {
        with_database(id, |connection| {
            let mut statement = connection
                .prepare_cached("SELECT payload FROM tiles WHERE lod = ? AND x = ? AND z = ?")?;
            let mut rows = statement.query([lod, x, z])?;
            let Some(row) = rows.next()? else {
                return Ok(std::ptr::null_mut());
            };
            let max_bytes = usize::try_from(max_bytes)
                .map_err(|_| "invalid voxel database maximum record length")?;
            let payload = row.get_ref(0)?.as_blob()?;
            if payload.is_empty() || payload.len() > max_bytes {
                return Err("invalid voxel database record length".into());
            }
            Ok(env.byte_array_from_slice(payload)?.into_raw())
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_PredictionVoxelStorage_upsert(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
    lod: jint,
    x: jint,
    z: jint,
    header: JByteArray,
    payload: JByteArray,
) {
    guarded(&mut env, |env| {
        let header = env.convert_byte_array(header)?;
        let payload = env.convert_byte_array(payload)?;
        with_database(id, |connection| {
            connection
                .prepare_cached(UPSERT)?
                .execute(params![lod, x, z, header, payload])?;
            Ok(())
        })
    })
}

fn delete(connection: &mut Connection, keys: &[jint]) -> Result<bool> {
    let transaction = connection.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let changed = {
        let mut statement =
            transaction.prepare_cached("DELETE FROM tiles WHERE lod = ? AND x = ? AND z = ?")?;
        let mut changed = false;
        for key in keys.chunks_exact(3) {
            changed |= statement.execute(params_from_iter(key))? != 0;
        }
        changed
    };
    transaction.commit()?;
    Ok(changed)
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_PredictionVoxelStorage_deleteKeys(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
    keys: JIntArray,
) -> jboolean {
    guarded(&mut env, |env| {
        let keys = packed_keys(env, &keys, usize::MAX)?;
        with_database(id, |connection| {
            // A completed edit must survive power loss even if its replacement does not.
            connection.pragma_update(None, "synchronous", "FULL")?;
            let deleted = delete(connection, &keys);
            let restored = connection.pragma_update(None, "synchronous", "NORMAL");
            let changed = deleted?;
            restored?;
            Ok(if changed { JNI_TRUE } else { JNI_FALSE })
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_PredictionVoxelStorage_reclaim(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
) -> jboolean {
    guarded(&mut env, |_| {
        with_database(id, |connection| {
            let free_pages: u32 =
                connection.pragma_query_value(None, "freelist_count", |row| row.get(0))?;
            let auto_vacuum: u32 =
                connection.pragma_query_value(None, "auto_vacuum", |row| row.get(0))?;
            if free_pages >= 1024 && auto_vacuum == 2 {
                let mut statement = connection.prepare("PRAGMA incremental_vacuum(256)")?;
                let mut rows = statement.query([])?;
                while rows.next()?.is_some() {}
                Ok(JNI_TRUE)
            } else {
                connection.query_row("PRAGMA wal_checkpoint(PASSIVE)", [], |_| Ok(()))?;
                Ok(JNI_FALSE)
            }
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_xantha_vss_client_prediction_PredictionVoxelStorage_closeDatabase(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
) {
    guarded(&mut env, |_| {
        let database = databases()
            .lock()
            .map_err(|_| "voxel database registry poisoned")?
            .remove(&id);
        drop(database);
        Ok(())
    })
}
