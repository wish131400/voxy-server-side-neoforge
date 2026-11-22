"""Verify integrated stage callers in the packaged Java bytecode."""


def verify_staged_worldgen(archive, class_references):
    prefix = "dev/xantha/vss/"

    def calls(owner, method, target, called):
        data = archive.read(prefix + owner + ".class")
        references = class_references(data)
        if not any(ref[:2] == (prefix + target, called)
                   for (name, _), entries in references.items() if name == method for ref in entries):
            raise ValueError("Missing worldgen stage call: " + owner + "." + method + " -> " + target + "." + called)

    for owner, method, target, called in [
        ("networking/server/session/WorldgenCodecSnapshot", "encodeNoiseGenerator", "common/worldgen/GeneratorStageCapabilities", "inspect"),
        ("client/prediction/ClientWorldgenProfileDecoder", "decodeJavaSampler", "client/prediction/ClientWorldgenProfileDecoder", "originalStages"),
        ("client/prediction/ClientWorldgenProfileDecoder", "originalStages", "client/prediction/PredictionOriginalStages", "<init>"),
        ("client/prediction/ClientTerrainSampler", "<init>", "client/prediction/PredictionDensityReplacements", "apply"),
        ("client/prediction/PredictionBackendSelection", "bind", "client/prediction/PredictionExecutionPlan", "resolve"),
        ("client/prediction/RustWorldgenDocument", "snapshot", "client/prediction/PredictionExecutionPlan", "nativeGenerator"),
        ("client/prediction/RustTerrainSampler", "exactSurfacePage", "client/prediction/RustTerrainSampler", "applyJavaSurface"),
        ("client/prediction/RustTerrainSampler", "decorationDisplayPage", "client/prediction/RustTerrainSampler", "applyJavaSurface"),
        ("client/prediction/RustTerrainSampler", "sampleGrid", "client/prediction/RustTerrainSampler", "applyJavaSurface"),
        ("client/prediction/RustTerrainSampler", "sampleDisplayPoints", "client/prediction/RustTerrainSampler", "applyJavaSurface"),
        ("client/prediction/PredictionVegetation", "generate", "client/prediction/RustTerrainSampler", "nativeDecorationCompatible"),
    ]:
        calls(owner, method, target, called)
