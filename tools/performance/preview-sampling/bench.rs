//! Offline benchmark, never linked into the shipped library.
use serde_json::Value;
use std::{env, fs, path::Path, time::Instant};
use vss_native_core::backend::World;
const W: usize = 66;
const N: usize = W * W;
type Row = [i32; 10];
include!("grid.rs");
fn position(i: usize, x: i32, z: i32, step: i32) -> (i32, i32) {
    (
        (x * 64 + (i % W) as i32 - 1) * step,
        (z * 64 + (i / W) as i32 - 1) * step,
    )
}
fn run(
    world: &World,
    x: i32,
    z: i32,
    step: i32,
    mode: i32,
    resident: &[Option<Row>],
) -> (Vec<Row>, Vec<bool>, f64, usize, usize) {
    let start = Instant::now();
    let mut calls = 0;
    let mut visited = vec![false; N];
    let mut fetch = |ask: &[usize], out: &mut [Row]| {
        if ask.is_empty() {
            return;
        }
        let mut groups: [Vec<usize>; 81] = std::array::from_fn(|_| Vec::new());
        for &i in ask {
            assert!(resident[i].is_none() && !visited[i]);
            visited[i] = true;
            groups[i / W / 8 * 9 + (i % W) / 8].push(i);
        }
        let mut query = |group: &[usize]| {
            let points: Vec<_> = group.iter().map(|&i| position(i, x, z, step)).collect();
            calls += 1;
            let samples = if mode == 0 {
                world.baseline_points(&points)
            } else if mode == 9 {
                world.uncapped_points(&points)
            } else {
                world.preview_points(&points)
            }
            .unwrap();
            assert_eq!(group.len(), samples.len());
            for (&i, r) in group.iter().zip(samples) {
                out[i] = r.values;
            }
        };
        for g in &mut groups {
            g.sort_unstable();
        }
        if (6..=8).contains(&mode) || mode == 10 {
            // Keep block locality, but fill a request across block boundaries.
            let packed: Vec<_> = groups.into_iter().flatten().collect();
            for group in packed.chunks(64) {
                query(group);
            }
        } else {
            for group in groups.iter().filter(|g| !g.is_empty()) {
                query(group);
            }
        }
    };
    let (mut rows, mut mask) = sample(step, if mode == 9 { 2 } else { mode }, resident, &mut fetch);
    let mut probes = 0;
    if matches!(mode, 7 | 8 | 10) {
        let t = &world.terrain;
        let id = t.graph.root("final_density").unwrap();
        let top = t.min_y + t.height - 1;
        let mut retry = Vec::new();
        for i in 0..N {
            if mask[i] {
                continue;
            }
            let h = rows[i][1];
            let (x, z) = position(i, x, z, step);
            let mut check = || {
                if mode == 8 && (rows[i][2] != 0 || h < t.sea_level) {
                    return false;
                }
                let mut s = t
                    .graph
                    .scratch(x & !15, z & !15, t.cell_width, t.cell_height)
                    .unwrap();
                let correction = t.graph.preview_correction(id);
                let mut solid = |y| {
                    probes += 1;
                    t.graph.raw_positive(id, [x, y, z], &mut s, correction)
                };
                // The unrefined scan hits top - 16*k. Two probes cannot
                // exclude disjoint high layers; mode 8 tests the whole prefix.
                let y = top - (top - (h - 1) + 15).div_euclid(16) * 16;
                if mode == 10 {
                    // Reject dry estimates near sea level and test the next two
                    // scan planes for a disconnected roof. For wet columns,
                    // also verify one plane below the sea to catch shoals.
                    if y < t.min_y || (rows[i][2] == 0 && y + 1 < t.sea_level) {
                        return false;
                    }
                    if (y + 16 <= top && solid(y + 16)) || (y + 32 <= top && solid(y + 32)) {
                        return false;
                    }
                    return solid(y) == (rows[i][2] == 0);
                }
                if mode == 7 {
                    return y >= t.min_y
                        && (y + 16 > top || !solid(y + 16))
                        && (rows[i][2] != 0 || solid(y));
                }
                let mut scan = top;
                while scan >= t.min_y && scan + 1 >= h - 16 && scan + 1 >= t.sea_level {
                    if solid(scan) {
                        // Bisection adds 0..12. Only accept a fully dry interval.
                        return scan + 13 <= h + 16;
                    }
                    scan -= 16;
                }
                false
            };
            if !check() {
                mask[i] = true;
                retry.push(i);
            }
        }
        fetch(&retry, &mut rows);
    }
    let ms = start.elapsed().as_secs_f64() * 1000.;
    for i in 0..N {
        assert_eq!(mask[i], visited[i] || resident[i].is_some());
    }
    (rows, mask, ms, calls, probes)
}
fn main() {
    let root = env::args().nth(1).unwrap();
    let root = Path::new(&root);
    let read = |name: &str| -> Value {
        serde_json::from_slice(&fs::read(root.join(format!("{name}.json"))).unwrap()).unwrap()
    };
    let seed = env::args().nth(2).unwrap().parse::<i64>().unwrap();
    let count = env::args().nth(3).unwrap().parse::<i32>().unwrap();
    assert!((1..=100).contains(&count));
    println!("seed,env,x,z,step,resident,depth,mode,full_ms,ms,calls,probes,sampled,interpolated,wet,shore,shorewrong,mat,rows_mismatch,abs,gt16,gt1px,max,hist");
    let labels: &[&str] = if root.is_file() {
        &["export"]
    } else {
        &["overworld", "large_biomes", "amplified"]
    };
    for &label in labels {
        let doc = if root.is_file() {
            serde_json::from_slice(&fs::read(root).unwrap()).unwrap()
        } else {
            let mut doc = read(label);
            for (key, file) in [
                ("block_definitions", "blocks"),
                ("biomes", "biomes"),
                ("grass_colormap", "grass"),
                ("foliage_colormap", "foliage"),
            ] {
                doc[key] = read(file);
            }
            doc
        };
        let modes = [0, 2, 4, 5, 6, 7, 8, 9, 10];
        let worlds: Vec<_> = (0..modes.len())
            .map(|_| World::new(seed, 0, doc.clone()).unwrap())
            .collect();
        for step in [8, 16] {
            for j in 0..count {
                let x = (37 * j + 21) % 127 - 250;
                let z = (71 * j + 13) % 127 + 278;
                let depth = [1024., 2048., 4096., 8192.][(j / 2 % 4) as usize];
                let px = 540. / (35f64.to_radians().tan() * depth);
                // Simulate alternating cold and aligned 16->64 promotions. No withheld
                // values are visible outside this retained set. Populate outside timing.
                let mut resident = vec![None; N];
                if j % 2 == 1 {
                    let ids: Vec<_> = (0..N)
                        .filter(|i| i % W % 4 == 1 && i / W % 4 == 1)
                        .collect();
                    for batch in ids.chunks(64) {
                        let points: Vec<_> =
                            batch.iter().map(|&i| position(i, x, z, step)).collect();
                        for (&i, r) in batch
                            .iter()
                            .zip(worlds[0].baseline_points(&points).unwrap())
                        {
                            resident[i] = Some(r.values);
                        }
                    }
                }
                let retained = resident.iter().flatten().count();
                let mut results = vec![None; modes.len()];
                for n in 0..modes.len() {
                    let k = (n + j as usize + (step / 8) as usize) % modes.len();
                    results[k] = Some(run(&worlds[k], x, z, step, modes[k], &resident));
                }
                let (ref orig, _, base, _, _) = *results[0].as_ref().unwrap();
                for k in 1..modes.len() {
                    let mode = modes[k];
                    let (rows, mask, ms, calls, probes) = results[k].as_ref().unwrap();
                    if mode == 6 {
                        let other = results[3].as_ref().unwrap();
                        assert_eq!(rows, &other.0);
                        assert_eq!(mask, &other.1);
                    }
                    let mut wet = 0;
                    let mut shore = 0;
                    let mut shorewrong = 0;
                    let mut mat = 0;
                    let mut err = 0;
                    let mut bad = 0;
                    let mut gt16 = 0;
                    let mut diff = 0;
                    let mut hist = vec![0usize; worlds[0].terrain.height as usize + 1];
                    for i in 0..N {
                        let a = orig[i];
                        let b = rows[i];
                        let xx = i % W;
                        let zz = i / W;
                        if mask[i]
                            || xx <= 1
                            || xx == 65
                            || zz <= 1
                            || zz == 65
                            || mode == 2
                            || mode == 9
                        {
                            assert_eq!(a, b, "{label} {x} {z} {step} {mode} {i}");
                        }
                        if xx == 0 || zz == 0 {
                            continue;
                        }
                        diff += (a != b) as usize;
                        let wrong = (a[2] != b[2]) as usize;
                        wet += wrong;
                        if xx > 1
                            && zz > 1
                            && xx < 65
                            && zz < 65
                            && [1, W]
                                .iter()
                                .any(|&o| a[2] != orig[i + o][2] || a[2] != orig[i - o][2])
                        {
                            shore += 1;
                            shorewrong += wrong;
                        }
                        mat += (a[4] != b[4]) as usize;
                        let d = a[1].abs_diff(b[1]) as usize;
                        if mode == 8 {
                            assert!(d <= 16 && wrong == 0);
                        }
                        if mode == 10 && (wrong != 0 || d > 16) {
                            eprintln!("outlier seed={seed} {label} step={step} point={:?} expected={:?} actual={:?}", position(i,x,z,step), &a[..3], &b[..3]);
                        }
                        hist[d] += 1;
                        err += d;
                        gt16 += (d > 16) as usize;
                        bad += (d as f64 * px > 1.) as usize;
                    }
                    let n = mask.iter().filter(|&&b| b).count();
                    let sampled = n - retained;
                    let missing = N - n;
                    let max = hist.iter().rposition(|&v| v != 0).unwrap();
                    let dist = hist
                        .iter()
                        .enumerate()
                        .filter(|(_, v)| **v > 0)
                        .map(|(i, v)| format!("{i}:{v}"))
                        .collect::<Vec<_>>()
                        .join(" ");
                    println!("{seed},{label},{x},{z},{step},{retained},{depth},{mode},{base:.5},{ms:.5},{calls},{probes},{sampled},{missing},{wet},{shore},{shorewrong},{mat},{diff},{err},{gt16},{bad},{max},{dist}");
                }
            }
        }
    }
}
