#!/usr/bin/env python3
"""Validate and pack tracked Hibi catalog snapshots for the backend image."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys


MODULE = Path(__file__).resolve().parent.parent / "shopping-catalog"
MAX_REVISION = 9_007_199_254_740_991


def revision(value):
    if not re.fullmatch(r"[1-9][0-9]{0,15}", value) or int(value) > MAX_REVISION:
        raise ValueError("invalid shopping catalog revision")
    return int(value)


def pack(bundle, output, previous=None, *, first=False):
    raw = (bundle / "revision.txt").read_text(encoding="ascii")
    if not raw.endswith("\n"):
        raise ValueError("expected revision.txt to end with a newline")
    current = revision(raw[:-1])
    snapshots = {current: bundle}
    history = bundle / "history"
    if history.exists():
        for directory in history.iterdir():
            number = revision(directory.name)
            if not directory.is_dir() or directory.is_symlink() or number >= current:
                raise ValueError("retained snapshots must precede the current revision")
            snapshots[number] = directory

    manifests, objects = {}, {}
    for number, source in sorted(snapshots.items()):
        subprocess.run([sys.executable, "-B", MODULE / "validate.py", source], check=True)
        paths = ["products.json", "locales/en.json", "locales/it.json"]
        paths += [p.relative_to(source).as_posix() for p in (source / "icons").glob("*.svg")]
        files = []
        for path in sorted(paths):
            data = (source / path).read_bytes()
            digest = hashlib.sha256(data).hexdigest()
            objects[digest] = data
            files.append({"path": path, "sha256": digest})
        manifests[number] = json.dumps({"schemaVersion": 1, "revision": number, "files": files},
                                       separators=(",", ":")).encode()

    if first and set(manifests) != {1}:
        raise ValueError("first shopping catalog image must contain only revision 1")
    if previous is not None:
        baseline = {revision(path.stem): path.read_bytes() for path in previous.iterdir()
                    if path.suffix == ".json"}
        if not baseline or not all(manifests.get(number) == data for number, data in baseline.items()):
            raise ValueError("candidate drops or changes a published shopping catalog revision")
        added = manifests.keys() - baseline.keys()
        if any(number <= max(baseline) for number in added):
            raise ValueError("candidate inserts a revision below the published high-water mark")
        if len(added) > 1:
            raise ValueError("one image may introduce at most one shopping catalog revision")

    output.mkdir(parents=True)
    for name, files in (("manifests", {f"{n}.json": data for n, data in manifests.items()}), ("objects", objects)):
        directory = output / name
        directory.mkdir()
        for filename, data in files.items():
            (directory / filename).write_bytes(data)
    print(f"Packaged shopping catalog revision {current} ({len(manifests)} manifests, {len(objects)} objects)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", type=Path, default=MODULE)
    parser.add_argument("--output", type=Path, required=True, help="new output directory; never overwrites an old package")
    gate = parser.add_mutually_exclusive_group()
    gate.add_argument("--previous-manifests", type=Path, help="manifests from the digest-pinned published image")
    gate.add_argument("--first-publication", action="store_true")
    args = parser.parse_args()
    try:
        pack(args.bundle, args.output, args.previous_manifests, first=args.first_publication)
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        print(f"Could not package the shopping catalog: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
