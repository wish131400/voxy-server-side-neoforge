//! World-local direct map for completed, one-corner sky scans.
//! Store the entire key and result in a single atomic word. A collision or
//! concurrent eviction can only lose a hit. No cache lifetime crosses a graph.
use std::sync::{OnceLock, atomic::{AtomicU64, Ordering}};

#[derive(Default)]
pub(super) struct SkyCache(OnceLock<Box<[AtomicU64]>>);

const SLOTS: usize = 1 << 16;

impl SkyCache {
    // Two signed 24-bit quart coordinates and two flags for the owning
    // chunk. A shared edge may have a different interpolation volume in
    // each chunk. Only call for a 16-aligned chunk and its 5x5 lattice.
    #[inline]
    pub(super) fn key(x: i32, z: i32, edge_x: bool, edge_z: bool) -> Option<u64> {
        let x = (x >> 2) + (1 << 23);
        let z = (z >> 2) + (1 << 23);
        if (x | z) as u32 >= 1 << 24 { return None; }
        Some(((x as u64) << 26) | ((z as u64) << 2) | ((edge_x as u64) << 1) | edge_z as u64)
    }

    #[inline]
    fn index(key: u64) -> usize {
        (key.wrapping_mul(0x9e3779b97f4a7c15) >> (64 - SLOTS.trailing_zeros())) as usize
    }

    #[inline]
    pub(super) fn get(&self, key: u64) -> Option<i32> {
        let word = self.0.get()?[Self::index(key)].load(Ordering::Relaxed);
        if word == 0 || word >> 14 != key { return None; }
        Some((word & 0x3fff) as i32 - 4097)
    }

    #[inline]
    pub(super) fn put(&self, key: u64, ceiling: i32) {
        if !(-4096..=4096).contains(&ceiling) { return; }
        let entries = self.0.get_or_init(|| (0..SLOTS).map(|_| AtomicU64::new(0)).collect());
        let word = (key << 14) | (ceiling + 4097) as u64;
        entries[Self::index(key)].store(word, Ordering::Relaxed);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn corner_cache_keeps_world_edge_and_collision_identity() {
        let cache = SkyCache::default();
        let key = SkyCache::key(-30000000, 30000000, false, true).unwrap();
        assert!(SkyCache::key(1 << 25, 0, false, false).is_none());
        cache.put(key, -4096);
        assert_eq!(cache.get(key), Some(-4096));
        assert_eq!(SkyCache::default().get(key), None);
        assert_eq!(cache.get(SkyCache::key(-30000000, 30000000, false, false).unwrap()), None);
        let other = (0..1_000_000u64).find(|&k| SkyCache::index(k) == SkyCache::index(key)).unwrap();
        cache.put(other, 4096);
        assert_eq!(cache.get(key), None);
        assert_eq!(cache.get(other), Some(4096));
    }
}
