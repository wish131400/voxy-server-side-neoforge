"""Check integrated runtime-worldgen and cache paths in a completed artifact."""

def verify_runtime_worldgen(archive, references):
    prefix = "dev/xantha/vss/"
    required = [
        ("networking/server/session/WorldgenCodecSnapshot", "common/worldgen/BiolithWorldgenContext", "capture"),
        ("networking/server/session/WorldgenCodecSnapshot", "common/worldgen/WorldgenRuntimeHooks", "changed"),
        ("client/prediction/ClientWorldgenProfileDecoder", "client/prediction/BiolithBiomeSource", "<init>"),
        ("client/prediction/BiolithBiomeSource", "common/worldgen/BiolithWorldgenContext", "additionalBiomes"),
        ("client/prediction/BiolithBiomeSource", "common/worldgen/BiolithWorldgenContext", "restore"),
        ("client/prediction/RustTerrainSampler", "client/prediction/PredictionSurfaceStage", "<init>"),
        ("client/prediction/PredictionSurfaceTerrainSampler", "client/prediction/PredictionSurfaceStage", "<init>"),
        ("client/prediction/PredictionDiskCache", "client/prediction/PredictionVoxelCache", "writeAndDigest"),
        ("client/prediction/PredictionPlacementExecutor", "client/prediction/PredictionIdentityPlans", "get"),
        ("client/prediction/PredictionTileBuild$TerrainGrid", "client/prediction/PredictionSurfaceRefinement", "basicPass"),
        ("client/prediction/PredictionGridSampler", "client/prediction/PredictionSurfaceRefinement", "completeGridSlice"),
        # Partial progress is persisted with monotonic quality, rather than rejected by pending().
        ("client/prediction/PredictionDiskCache", "client/prediction/PredictionSurfaceRefinement", "quality"),
        ("client/prediction/PredictionVoxelCache", "client/prediction/PredictionVoxelData", "surfaceRefinement"),
        ("client/prediction/PredictionSurfaceTerrainSampler", "client/prediction/ClientTerrainSampler", "sampleLodGridRequest"),
        ("client/prediction/PredictionBackendSelection$Snapshot", "common/worldgen/WorldgenJson", "cacheSha256"),
        ("client/prediction/FreeTerraForgedDecorationContext", "client/prediction/PredictionFeatureContext", "predictionContext"),
    ]
    for owner, target, method in required:
        calls = references(archive.read(prefix + owner + ".class"))
        if not any(ref[:2] == (prefix + target, method) for entries in calls.values() for ref in entries):
            raise ValueError("Missing runtime worldgen integration: " + owner + " -> " + target + "." + method)

    calls = references(archive.read(prefix + "client/prediction/RustTerrainSampler.class"))
    def method_calls(methods, name):
        return [ref for key, entries in methods.items()
                if (key[0] if isinstance(key, tuple) else key) == name for ref in entries]

    fill = method_calls(calls, "fillNativeChunk")
    timer = prefix + "client/prediction/PredictionSamplingTimers"
    backend = prefix + "client/prediction/RustWorldgenBackend"
    timed = references(archive.read(timer + ".class"))
    for method in ("columns", "rawChunk"):
        targets = method_calls(timed, method)
        if not any(ref[:2] == (timer, method) for ref in fill) or not any(
                ref[:2] == (backend, method) for ref in targets):
            raise ValueError("Missing timed raw native surface input: " + method)
        if any(ref[0] in (backend, timer) and ref[1] == "interiorColumns" for ref in fill + targets):
            raise ValueError("Duplicate native material stage before Java surface hooks")
