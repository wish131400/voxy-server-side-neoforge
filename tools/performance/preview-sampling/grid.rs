fn sample(
    step: i32,
    mode: i32,
    resident: &[Option<Row>],
    mut fetch: impl FnMut(&[usize], &mut [Row]),
) -> (Vec<Row>, Vec<bool>) {
    let mut g = vec![[0; 10]; N];
    let mut mask = vec![false; N];
    let mut ask = Vec::with_capacity(N);
    for i in 0..N {
        if let Some(value) = resident[i] {
            g[i] = value;
            mask[i] = true;
            continue;
        }
        let (x, z) = (i % W, i / W);
        if mode < 3
            || x <= 1
            || x == 65
            || z <= 1
            || z == 65
            || (x % 2 == 1 && z % 2 == 1 && (x + z) % 4 == 2)
        {
            mask[i] = true;
            ask.push(i);
        }
    }
    fetch(&ask, &mut g);
    if mode < 3 {
        return (g, mask);
    }
    // Each 4x4 has 4 shared corners, a centre and one off-lattice validation point.
    let mut danger = vec![false; N];
    let mut probes = Vec::new();
    ask.clear();
    for z in (0..64).step_by(4) {
        for x in (0..64).step_by(4) {
            let i = (z + 1) * W + x + 1;
            let idx = [i, i + 4, i + 4 * W, i + 4 * W + 4, i + 2 * W + 2];
            let xy = (x as u32).wrapping_mul(0x91efcbb3) ^ (z as u32).wrapping_mul(0xa511e9b3);
            let corner = (xy >> 30) as usize;
            let a = idx[corner];
            let c = idx[4];
            let probe = (a + c) / 2;
            let h = idx.map(|j| g[j][1]);
            let span = h.iter().max().unwrap() - h.iter().min().unwrap();
            let risk = span > if mode >= 5 { 24 } else { 40 }
                || idx
                    .iter()
                    .any(|&j| g[j][2] != g[i][2] || g[j][3] & (1 << 29) != 0);
            probes.push((i, a, c, probe, risk));
            if !risk && !mask[probe] {
                mask[probe] = true;
                ask.push(probe);
            }
        }
    }
    fetch(&ask, &mut g);
    for (i, a, c, p, risk) in probes {
        if risk
            || mask[p]
                && ((2 * g[p][1] - g[a][1] - g[c][1]).abs() > if mode >= 5 { 10 } else { 18 }
                    || g[p][2] != g[a][2]
                    || g[p][3] & 3 != g[a][3] & 3)
        {
            for dz in 0..=4 {
                for dx in 0..=4 {
                    danger[i + dz * W + dx] = true;
                }
            }
        }
    }
    let limit = if mode == 4 { step / 2 } else { 4 };
    for (s, diag) in [(2, false), (1, true), (1, false)] {
        ask.clear();
        for z in (s..64).step_by(s) {
            for x in (s..64).step_by(s) {
                let i = (z + 1) * W + x + 1;
                if mask[i]
                    || if diag {
                        x % 2 == 0 || z % 2 == 0
                    } else {
                        (x + z) % (2 * s) == 0
                    }
                {
                    continue;
                }
                let a = if diag { W + 1 } else { 1 } * s;
                let b = if diag { W - 1 } else { W } * s;
                let idx = [i - a, i + a, i - b, i + b];
                let p = idx.map(|j| g[j]);
                let h = p.map(|r| r[1]);
                let high = *h.iter().max().unwrap();
                let low = *h.iter().min().unwrap();
                let residual = (h[0] + h[1] - h[2] - h[3]).abs();
                let edge = if mode == 4 { 8 } else { 12 };
                let unsafe_area = danger[i]
                    || p.iter().any(|r| {
                        r[2] != p[0][2]
                            || r[3] & (1 << 29) != 0
                            || r[2] != 0 && (r[1] != p[0][1] || r[1] - r[0] <= edge)
                            || r[3] & 3 != p[0][3] & 3
                            || mode >= 5 && r[4] != p[0][4]
                    })
                    || residual > limit
                    || high - low > if mode >= 5 { 12 } else { step * 2 * s as i32 };
                if unsafe_area {
                    mask[i] = true;
                    ask.push(i);
                    continue;
                }
                let y = (h.iter().sum::<i32>() + 2).div_euclid(4);
                let mut row = *p.iter().min_by_key(|r| (r[1] - y).abs()).unwrap();
                row[1] = y;
                row[0] = if row[2] == 0 {
                    y
                } else {
                    ((p.iter().map(|r| r[0]).sum::<i32>() + 2).div_euclid(4)).min(y - 1)
                };
                g[i] = row;
            }
        }
        fetch(&ask, &mut g);
    }
    (g, mask)
}
