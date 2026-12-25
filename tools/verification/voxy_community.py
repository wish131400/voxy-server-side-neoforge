"""Verify community fixtures and merge Voxy engines into a voxyCompatMatrix input.

python tools/verification/voxy_community.py build/community --download --base existing.json
The download flag is optional. Roxy adapters are recorded separately.
"""

import argparse
import hashlib
import json
from pathlib import Path
import urllib.request
import zipfile


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--download", action="store_true")
    parser.add_argument("--base", type=Path)
    args = parser.parse_args()
    directory = args.directory.resolve()
    directory.mkdir(exist_ok=True, parents=True)
    engines, adapters = {}, {}
    if args.base:
        for row in json.loads(args.base.read_text(encoding="utf-8-sig")):
            path = Path(row["jar"]).resolve()
            sha = digest(path)
            if row.get("sha256", sha) != sha:
                raise ValueError(f"Base SHA256 mismatch for {path}")
            engines.setdefault(sha, dict(row, jar=path.as_posix(), sha256=sha))

    fixtures = Path(__file__).with_name("voxy-community.json")
    for item in json.loads(fixtures.read_text(encoding="utf-8")):
        name, sha = item["name"], item["sha256"]
        path = directory / name
        if path.name != name or path.suffix != ".jar":
            raise ValueError(name)
        if args.download and not path.exists():
            with urllib.request.urlopen(item["url"], timeout=120) as response:
                data = response.read()
            if hashlib.sha256(data).hexdigest() != sha:
                raise ValueError(f"Download SHA256 mismatch for {name}")
            with path.open("xb") as output:
                output.write(data)
        if digest(path) != sha:
            raise ValueError(f"Local SHA256 mismatch for {name}")
        adapter = item["kind"] == "roxy"
        with zipfile.ZipFile(path) as archive:
            archive.getinfo("net/rasanovum/roxy/patch/RoxyVoxyRenderPatch.class" if adapter
                            else "me/cortex/voxy/common/world/WorldSection.class")
        target = adapters if adapter else engines
        target.setdefault(sha, dict(id=item["kind"] + sha[:16], jar=path.as_posix(), sha256=sha))

    for name, rows in (("voxy-matrix", engines), ("roxy-adapters", adapters)):
        path = directory / (name + ".json")
        path.write_text(json.dumps(list(rows.values()), indent=2) + "\n", encoding="utf-8")
        print(f"{path} ({len(rows)} distinct builds)")


if __name__ == "__main__":
    main()
