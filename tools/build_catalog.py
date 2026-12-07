#!/usr/bin/env python3
"""Build the driver catalog index and the set of drivers bundled inside the app.

Usage:  python3 tools/build_catalog.py

Reads   driver-catalog/packs/*.json   (one driver pack per file; "match" and "priority" say which printers it is for)
Writes  driver-catalog/index.json     (what the app downloads; carries the SHA-256 of every pack)
        app/src/main/assets/drivers/  (packs whose id starts with "generic-", used offline)
"""
import hashlib, json, pathlib, shutil

root = pathlib.Path(__file__).resolve().parent.parent
packs_dir = root / "driver-catalog" / "packs"
assets = root / "app" / "src" / "main" / "assets" / "drivers"
LANGUAGES = {"PDF", "PWG", "URF", "PCL5", "PCL5C", "POSTSCRIPT", "ESCPOS", "ESCP2", "JPEG"}

def entry(path):
    raw = path.read_bytes()
    pack = json.loads(raw)
    assert pack["id"] == path.stem, f"{path.name}: id must equal the file name"
    assert pack["language"] in LANGUAGES, f"{path.name}: unknown language {pack['language']}"
    return {
        "id": pack["id"], "name": pack["name"], "version": pack["version"],
        "url": f"packs/{path.name}", "sha256": hashlib.sha256(raw).hexdigest(),
        "match": pack.get("match", {}), "priority": pack.get("priority", 0),
    }

entries = [entry(p) for p in sorted(packs_dir.glob("*.json"))]
(root / "driver-catalog" / "index.json").write_text(json.dumps({"schema": 1, "drivers": entries}, indent=2) + "\n")

if assets.exists():
    shutil.rmtree(assets)
assets.mkdir(parents=True)
bundled = [e for e in entries if e["id"].startswith("generic-")]
for e in bundled:
    shutil.copy(packs_dir / f"{e['id']}.json", assets / f"{e['id']}.json")
(assets / "index.json").write_text(json.dumps({"schema": 1, "drivers": bundled}, indent=2) + "\n")
print(f"{len(entries)} packs in catalog, {len(bundled)} bundled in the app")
