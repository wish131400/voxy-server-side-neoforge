"""Check platform-independent VSS sources across sibling checkouts without changing them."""
from pathlib import Path
import argparse
import hashlib

COMMON = (
    "client/prediction/PredictionBuildMetrics.java",
    "client/prediction/PredictionDetailSampler.java",
    "networking/client/LodRequestScan.java",
    "networking/client/ScanBudget.java",
    "client/prediction/PredictionBuildLifecycle.java",
    "client/prediction/PredictionClientPreparation.java",
    "client/prediction/PredictionColumnSet.java",
    "client/prediction/PredictionTileStates.java",
    "client/prediction/PredictionRegionStorage.java",
    "client/prediction/PredictionInputSnapshots.java",
    "client/prediction/PredictionPlanningPipeline.java",
    "client/prediction/PredictionCompiledClimate.java",
    "client/prediction/PredictionPlanPreparation.java",
    "networking/client/DeferredColumnQueue.java",
    "networking/server/broadcast/PlayerBuckets.java",
    "networking/server/hints/TerrainRegionNoise.java",
)

def verify(roots):
    errors = []
    for name in COMMON:
        versions = {}
        for root in roots:
            path = root / "src/main/java/dev/xantha/vss" / name
            if not path.is_file():
                errors.append(f"missing {path}")
                continue
            data = path.read_text(encoding="utf-8-sig").encode("utf-8")
            versions[root.name] = hashlib.sha256(data).hexdigest()[:16]
        if len(set(versions.values())) > 1:
            errors.append(f"{name} differs in {versions}")
    if errors:
        raise SystemExit("\n".join(errors))
    print(f"{len(COMMON)} shared sources matched across {len(roots)} checkouts")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("roots", nargs="*", type=Path, help="project roots, defaults to the three sibling checkouts")
    parent = Path(__file__).resolve().parents[3]
    roots = parser.parse_args().roots or [parent / n for n in
        ("voxyserverside-neoforge-1.21.1", "voxyserverside", "voxy-server-side-Horizon")]
    roots = list(dict.fromkeys(r.resolve() for r in roots))
    if len(roots) < 2:
        parser.error("provide at least two distinct project roots")
    verify(roots)
