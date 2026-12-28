use serde_json::{json, Value};
use std::{
    fs,
    path::Path,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
};
use vss_native_core::{
    backend::World,
    blocks::{Palette, Volume},
};

fn document() -> Value {
    let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/worldgen");
    let read = |name: &str| {
        serde_json::from_str::<Value>(&fs::read_to_string(root.join(name)).unwrap()).unwrap()
    };
    let mut doc = read("nether.json");
    for (key, file) in [
        ("block_definitions", "blocks.json"),
        ("biomes", "biomes.json"),
        ("grass_colormap", "grass.json"),
        ("foliage_colormap", "foliage.json"),
    ] {
        doc[key] = read(file);
    }
    doc
}

#[test]
fn complete_material_columns_match_full_surface_pass_in_all_nether_biomes() {
    for biome in [
        "crimson_forest",
        "warped_forest",
        "soul_sand_valley",
        "basalt_deltas",
        "nether_wastes",
    ] {
        let mut doc = document();
        doc["biome_source"] =
            json!({"type":"minecraft:fixed","biome":format!("minecraft:{biome}")});
        let world = Arc::new(World::new(42, 0, doc).unwrap());
        let mut dense = world.surface_region(-1, 0, 1).unwrap();
        let mut proxy = world.interior_proxy(-1, 0).unwrap();
        let mut caves = 0;
        for x in -16..0 {
            for z in 0..16 {
                let column = world.interior_column(x, z).unwrap();
                assert!(Arc::ptr_eq(&column, &world.interior_column(x, z).unwrap()));
                for y in 0..128 {
                    let actual = column[y as usize];
                    assert_eq!(actual, dense.get([x, y, z]), "{biome} {x},{y},{z}");
                    assert_eq!(actual, proxy.get([x, y, z]));
                    if y > 32 && y < 100 && world.palette.is_air(actual) {
                        caves += 1;
                    }
                }
                for kind in 0..4 {
                    assert_eq!(proxy.heightmap(x, z, kind), dense.heightmap(x, z, kind));
                }
            }
        }
        assert!(caves > 0);
    }
}

#[test]
fn interior_proxy_reads_only_touched_columns_and_rolls_back_cave_edits() {
    let mut palette = Palette::from_json(&document()["block_definitions"]).unwrap();
    let rock = palette.named("minecraft:netherrack").unwrap();
    let air = palette.air;
    let count = Arc::new(AtomicUsize::new(0));
    let calls = Arc::clone(&count);
    let mut volume = Volume::interior_proxy(
        [-16, 0, -16],
        32,
        32,
        128,
        palette,
        Box::new(move |_, _| {
            calls.fetch_add(1, Ordering::Relaxed);
            Ok(Arc::new(
                (0..128)
                    .map(|y| if y < 40 || y >= 90 { rock } else { air })
                    .collect(),
            ))
        }),
    )
    .unwrap();
    assert!(volume.blocks.is_empty());
    assert_eq!(count.load(Ordering::Relaxed), 0);
    assert_eq!(volume.get([-1, 50, -1]), air);
    assert_eq!(volume.get([-1, 95, -1]), rock);
    assert_eq!(count.load(Ordering::Relaxed), 1);
    volume.begin().unwrap();
    volume.set([-1, 50, -1], rock);
    volume.set([-1, 95, -1], air);
    volume.finish(false).unwrap();
    assert_eq!(volume.get([-1, 50, -1]), air);
    assert_eq!(volume.get([-1, 95, -1]), rock);
    assert!(volume.published.is_empty());
    let mut failed = Volume::interior_proxy(
        [0, 0, 0],
        16,
        16,
        128,
        volume.palette.clone(),
        Box::new(|_, _| Err("missing".into())),
    )
    .unwrap();
    failed.begin().unwrap();
    failed.set([0, 50, 0], rock);
    failed.get([1, 50, 0]);
    assert!(failed.finish(true).is_err());
    assert!(failed.published.is_empty());
}

#[test]
fn dimension_write_height_is_independent_of_noise_height() {
    let mut doc=document();doc["vss_dimension_bounds"]=json!({"min_y":-16,"height":288});
    let world=Arc::new(World::new(42,0,doc).unwrap());
    let rock=world.palette.clone().named("minecraft:netherrack").unwrap();let air=world.palette.air;
    let base=world.interior_column(1,1).unwrap();assert_eq!(base.len(),128);
    let mut volume=world.interior_proxy(0,0).unwrap();
    for y in 0..128 {assert_eq!(base[y as usize],volume.get([1,y,1]));}
    assert_eq!(air,volume.get([1,-1,1]));assert_eq!(air,volume.get([1,160,1]));
    volume.begin().unwrap();volume.set([1,160,1],rock);volume.finish(true).unwrap();
    assert_eq!(rock,volume.get([1,160,1]));assert!(!volume.incomplete);
    volume.begin().unwrap();volume.set([1,161,1],rock);volume.finish(false).unwrap();
    assert_eq!(air,volume.get([1,161,1]));
    let mut surface=world.decoration_proxy(0,0,true).unwrap();
    assert_eq!(air,surface.get([1,-1,1]));assert_eq!(air,surface.get([1,160,1]));
    surface.set([1,160,1],rock);assert_eq!(rock,surface.get([1,160,1]));
}

#[test]
fn horizontal_and_vertical_climate_match_full_surface_at_quart_boundaries() {
    for vertical in [false, true] {
        let mut doc = document();
        if vertical {
            doc["settings"]["noise_router"]["temperature"] = json!({
                "type":"minecraft:y_clamped_gradient","from_y":0,"to_y":128,
                "from_value":-1.0,"to_value":1.0
            });
        }
        let world = Arc::new(World::new(-4419, 7301, doc).unwrap());
        for (cx,cz) in [(-28,25), (0,-1), (95,-93)] {
            let mut dense = world.surface_region(cx, cz, 1).unwrap();
            for x in cx*16..cx*16+16 {
                for z in cz*16..cz*16+16 {
                    let column = world.interior_column(x,z).unwrap();
                    for (y, &state) in column.iter().enumerate() {
                        assert_eq!(state, dense.get([x,y as i32,z]), "vertical={vertical} {x},{y},{z}");
                    }
                }
            }
        }
    }
}
