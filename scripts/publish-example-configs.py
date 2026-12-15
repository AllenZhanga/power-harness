#!/usr/bin/env python3
"""Explicitly publish developer examples via the versioned configuration API."""
import argparse
import json
from pathlib import Path
import runpy
import uuid

root = Path(__file__).resolve().parent.parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--mock-only", action="store_true", help="Skip business examples and workspace defaults")
args = parser.parse_args()
client = runpy.run_path(str(root / "scripts/api-smoke.py"))["Client"]()
client.login()
items = {(v["kind"], v["config_key"]): v for v in client.admin("/configs")["items"]}
for sample in json.loads((root / "examples/configs.json").read_text())["configs"]:
    key = (sample["kind"], sample["config_key"])
    if args.mock_only and key not in {("model", "mock"), ("model", "mock-asr"), ("agent", "mock-agent")}:
        continue
    cfg = items.get(key)
    if cfg:
        current = client.admin("/configs/" + cfg["id"])
        published = next((v for v in current["versions"] if v["id"] == current.get("published_version_id")), None)
        if published and published["document"] == sample["document"]:
            continue
        if args.mock_only:
            raise SystemExit(f"Existing configuration differs, left untouched: {key}")
    else:
        cfg = client.admin("/configs", {k: sample[k] for k in ("kind", "config_key", "name")})
    path = "/configs/" + cfg["id"] + "/versions"
    draft = client.admin(path, {"version_key": "dev-" + uuid.uuid4().hex[:12], "document": sample["document"]})
    path += "/" + draft["id"]
    validation = client.admin(path + "/validate", {})
    if not validation["valid"]:
        raise AssertionError(validation)
    client.admin(path + "/publish", {"expected_version": draft["version"], "validated_digest": validation["digest"]})
    print("Published", *key, flush=True)
