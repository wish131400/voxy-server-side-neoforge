use super::*;

#[test]
fn sky_plan_preserves_overhangs_and_shared_cells() {
    check(include_str!("../../tests/fixtures/worldgen/overworld.json"));
}

fn check(data: &str) {
    let doc: Value = serde_json::from_str(data).unwrap();
    let t = Terrain::from_document(303030, &doc).unwrap();
    let plan = t.sky.expect("stock overworld should use the air scan");
    let mut reference = Terrain::from_document(303030, &doc).unwrap();
    reference.sky = None;
    let mut job = t.job(0, 0, false).unwrap();
    let mut skipped = false;
    for (cx, cz) in [
        (41344, 35392),
        (-16, -16),
        (0, 0),
        (44992, 34992),
        (-29499984, 29499984),
    ] {
        job.reset_display_chunk(cx, cz).unwrap();
        job.display = true;
        let mut exact = reference.job(cx, cz, false).unwrap();
        let top = t.min_y + t.height;
        skipped |= plan.ceiling(&t.graph, &mut job.scratch, [cx, cz], t.min_y, top, true) < top;
        // Visit lattice points first, then zero-weight edges and interior
        // columns in a different order. No single-column proof may leak.
        for shared in [false, true] {
            job.reuse_density_cells = shared;
            for i in 0..256 {
                let k = if shared { (157 * i) & 255 } else { i };
                let (x, z) = (cx + (k & 15), cz + (k >> 4));
                assert_eq!(
                    job.density_surface(x, z),
                    exact.density_surface(x, z),
                    "{x} {z} shared={shared}"
                );
            }
        }
        // A fresh job has no local corner history. Check the shared proof
        // against the descending reference at lattice edges and interiors.
        let mut fresh = t.job(cx, cz, false).unwrap();
        fresh.display = true;
        for (dx, dz) in [(15, 15), (4, 8), (0, 0), (0, 15), (15, 0), (7, 3)] {
            let (x, z) = (cx + dx, cz + dz);
            assert_eq!(fresh.density_surface(x, z), exact.density_surface(x, z));
        }
    }
    assert!(skipped);
}

#[test]
fn sky_plan_declines_unrecognized_density() {
    let mut doc: Value =
        serde_json::from_str(include_str!("../../tests/fixtures/worldgen/overworld.json")).unwrap();
    doc["settings"]["noise_router"]["final_density"] = serde_json::json!(1.);
    let t = Terrain::from_document(123, &doc).unwrap();
    assert!(t.sky.is_none());
    let mut j = t.job(-16, 0, false).unwrap();
    j.display = true;
    assert_eq!(j.density_surface(-1, 0), Some(t.min_y + t.height - 1));
}

#[test]
fn classic_air_scan_matches_ordered_initial_and_high_terrain() {
    for vertical in [1, 2] {
        let mut doc: Value = serde_json::from_str(include_str!(
            "../../tests/fixtures/worldgen/overworld.json"
        )).unwrap();
        doc["settings"]["noise"]["size_vertical"] = serde_json::json!(vertical);
        let router = &mut doc["settings"]["noise_router"];
        let gradient = serde_json::json!({
            "type":"minecraft:y_clamped_gradient", "from_y":-64,
            "to_y":320, "from_value":-64.0, "to_value":320.0
        });
        if vertical == 2 {
            router["initial_density_without_jaggedness"] = serde_json::json!({
                "type":"minecraft:cache_2d", "argument":gradient
            });
        }
        let mut branch = &mut router["final_density"]["argument1"]["argument"]["argument2"]
            ["argument"]["argument"];
        for _ in 0..6 {
            branch = &mut branch["argument2"];
        }
        assert_eq!(branch["type"], "minecraft:range_choice");
        if vertical == 1 {
            branch["when_in_range"]["argument1"] = serde_json::json!({
                "type":"minecraft:max", "argument1":"minecraft:overworld/sloped_cheese",
                "argument2":{
                    "type":"minecraft:range_choice", "input":gradient,
                    "min_inclusive":188.0, "max_exclusive":189.0,
                    "when_in_range":1.0, "when_out_of_range":-64.0
                }
            });
            branch["when_in_range"]["argument2"] = serde_json::json!(2.0);
        } else {
            branch["input"] = serde_json::json!("minecraft:overworld/depth");
            branch["when_in_range"]["argument1"] = branch["input"].clone();
        }
        let t = Terrain::from_document(303030, &doc).unwrap();
        assert!(t.sky.is_some(), "vertical={vertical}");
        let mut reference = Terrain::from_document(303030, &doc).unwrap();
        reference.sky = None;
        for (cx, cz) in [(-16, -16), (41344, 35392)] {
            let mut exact = reference.job(cx, cz, false).unwrap();
            for shared in [false, true] {
                let mut job = t.job(cx, cz, false).unwrap();
                job.display = true;
                job.reuse_density_cells = shared;
                for (dx, dz) in [(0, 0), (4, 8), (15, 15), (0, 15), (7, 3)] {
                    let (x, z) = (cx + dx, cz + dz);
                    let expected = exact.density_surface(x, z);
                    if vertical == 1 {
                        assert!(expected.unwrap() >= 188);
                    }
                    assert_eq!(job.density_surface(x, z), expected,
                        "vertical={vertical} shared={shared} at {x} {z}");
                }
            }
        }
    }
}
