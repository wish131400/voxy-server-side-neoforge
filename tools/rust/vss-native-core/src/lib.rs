//! VSS native kernels.
//!
//! The public ABI deliberately contains no Minecraft types. Java remains the
//! owner of registries, resource-pack models and worldgen objects; this crate
//! provides the source-built terrain, density, aquifer, surface, biome and
//! vegetation pipeline through JNI ABI 6, alongside the noise-only ABI 1 probe
//! for validation. World state is leased across calls and results
//! use bounded native volumes or caller-owned direct buffers.

#![deny(unsafe_op_in_unsafe_fn)]

pub mod ac_simplex;
pub mod backend;
pub mod beard;
pub mod biome;
pub mod blended_noise;
pub mod blocks;
pub mod climate;
pub mod decoration;
pub mod density;
mod freeterraforged_cells;
pub mod freeterraforged_filters;
pub mod freeterraforged_noise;
mod jni_noise;
mod jni_voxel_storage;
mod jni_worldgen;
mod java_surface;
pub mod lithostitched;
pub mod noise;
pub mod providers;
pub mod prof;
pub mod random;
pub mod surface;
pub mod terrain;
pub mod vegetation;
