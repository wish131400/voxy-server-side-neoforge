"""Compare shared VSS logic against NeoForge. Only --sync updates clean, tracked targets."""
import argparse
import difflib
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


BASE = Path(__file__).resolve().parents[2]
JAVA = Path("src/main/java/dev/xantha/vss")
SHARED = (
    "client/prediction/PredictionBiomeBatch.java",
    "client/prediction/PredictionDispatch.java",
    "compat/VoxyPublicationFeedback.java",
    "client/prediction/PredictionClientPreparation.java",
    "client/prediction/PredictionSurfaceQueue.java",
    "client/prediction/PredictionWorkOrder.java",
)


def normalized(data):
    return data.replace(b"\r\n", b"\n").replace(b"\r", b"\n")


def check_clean(root, relative, original):
    path = root / relative
    if path.resolve() != path or not (root / ".git").exists():
        raise ValueError(f"Refusing a linked path or non-checkout: {path}")

    def git(*args):
        return subprocess.check_output(["git", "-C", str(root), *args])

    name = relative.as_posix()
    if (git("status", "--porcelain", "--", name)
            or normalized(git("show", "HEAD:" + name)) != normalized(original)
            or path.read_bytes() != original):
        raise ValueError(f"Refusing to overwrite local changes: {path}")


def verify(projects, sync):
    changes = []
    for name in SHARED:
        relative = JAVA / name
        expected = normalized((BASE / relative).read_bytes())
        for platform, root in projects.items():
            original = (root / relative).read_bytes()
            actual = normalized(original)
            if actual == expected:
                continue
            changes.append((root, relative, original, expected))
            print(f"Mismatch: {platform}/{name}")
            print("".join(difflib.unified_diff(
                actual.decode("utf-8").splitlines(True), expected.decode("utf-8").splitlines(True),
                fromfile=f"{platform}/{name}", tofile=f"neoforge/{name}", n=2)))
    if changes and not sync:
        return 1

    # Preflight the entire batch, then recheck each target immediately before replacing it.
    for root, relative, original, expected in changes:
        check_clean(root, relative, original)
    for root, relative, original, expected in changes:
        path = root / relative
        with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
            temporary = Path(stream.name)
        try:
            temporary.write_bytes(expected.replace(b"\n", b"\r\n") if b"\r\n" in original else expected)
            shutil.copymode(path, temporary)
            check_clean(root, relative, original)
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)
        print(f"Updated: {path}")
    if changes:
        return verify(projects, False)
    print(f"OK: {len(SHARED)} shared components match across NeoForge, Forge and Fabric.")
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--forge", type=Path, default=BASE.parent / "voxyserverside")
    parser.add_argument("--fabric", type=Path, default=BASE.parent / "voxy-server-side-Horizon")
    parser.add_argument("--sync", action="store_true", help="Copy NeoForge changes to clean tracked files only")
    args = parser.parse_args()
    try:
        sys.exit(verify({"forge": args.forge.resolve(), "fabric": args.fabric.resolve()}, args.sync))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"Shared core check failed: {error}")
