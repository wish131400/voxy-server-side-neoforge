//! Reproduce a single outlier from bench without a renderer or a game session.
use std::{env, fs};
use vss_native_core::{density::Mode, terrain::Terrain};
fn main() {
    let mut args = env::args().skip(1);
    let file = args.next().expect("document.json");
    let seed = args.next().expect("seed").parse().unwrap();
    let x = args.next().expect("x").parse::<i32>().unwrap();
    let z = args.next().expect("z").parse::<i32>().unwrap();
    let step = args.next().expect("step").parse::<i32>().unwrap();
    let doc = serde_json::from_slice(&fs::read(file).unwrap()).unwrap();
    let t = Terrain::from_document(seed, &doc).unwrap();
    let g = &t.graph;
    let id = g.root("final_density").unwrap();
    let scratch = |x: i32, z: i32| {
        g.scratch(x & !15, z & !15, t.cell_width, t.cell_height)
            .unwrap()
    };
    for dz in -2..=2 {
        for dx in -2..=2 {
            let (u, v) = (x + dx * step, z + dz * step);
            print!("{:5}", t.preview_height(u, v, &mut scratch(u, v)));
        }
        println!();
    }
    let mut s = scratch(x, z);
    let mut y = t.min_y + t.height - 1;
    loop {
        let raw = g.compute(id, [x, y, z], Mode::Raw, &mut s);
        println!("{y},{raw:.9},{}", raw > 0.);
        if y == t.min_y {
            break;
        }
        y = (y - 16).max(t.min_y);
    }
}
