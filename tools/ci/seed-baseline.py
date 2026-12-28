#!/usr/bin/env python3
"""Seed the local 1.1.22 component baseline into GitHub Releases (one-time).

Actions builds restore the previous baseline from published releases
(tools/ci/restore-release-baseline.py). The 1.1.22 baseline was produced by
local packaging, so no release carries it yet. This script downloads the
exact published packages from the public YanPlay market, verifies every
SHA-256 against the market catalog (and the supported-UI pins), then creates:

- the supported-UI release named by tools/plugin-api/supported-ui.json
  (yanplay-1.1.1) with the two pinned ui 1.1.1 packages;
- the baseline release yanplay-1.1.22-baseline with
  mobile-release-state.json, all 24 baseline plugins (both ABIs) and the
  host APK, which is everything restore-release-baseline.py requires.

Idempotent: a release that already exists with the expected asset names is
left untouched. No signing key is involved; packages are copied byte-for-byte
from the market.
"""
import argparse
import hashlib
import json
import os
import subprocess
import sys
import urllib.request
from pathlib import Path
from urllib.parse import urljoin

ROOT = Path(__file__).resolve().parents[2]
MARKET_CATALOG = "https://yanwuchenxi.github.io/YanPlay-market/catalog.json"
BASELINE_TAG = "yanplay-1.1.22-baseline"
STATE_FILE = ROOT / "tools/ci/seed-baseline/mobile-release-state.json"


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch(url, destination):
    request = urllib.request.Request(url, headers={"User-Agent": "YanPlay-seed-baseline"})
    with urllib.request.urlopen(request, timeout=300) as response, open(destination, "wb") as output:
        for chunk in iter(lambda: response.read(1024 * 1024), b""):
            output.write(chunk)


def wanted_packages():
    """(identity, abi, version, filename) for baseline plugins, host, supported UI."""
    state = json.loads(STATE_FILE.read_text(encoding="utf-8"))
    baseline, versions = state["baseline"], state["versions"]
    items = []
    for key, entry in sorted(baseline["plugins"].items()):
        identity, abi = key.split("/")
        items.append((identity, abi, entry["version"], f"{identity}-{abi}-v{entry['version']}.koreplugin"))
    host_version = versions["hostVersion"]
    items.append(("host", "arm64-v8a", host_version, f"YanPlay-mobile-universal-v{host_version}.apk"))
    policy = json.loads((ROOT / "tools/plugin-api/supported-ui.json").read_text(encoding="utf-8"))
    supported = [("ui", abi, policy["version"], f"ui-{abi}-v{policy['version']}.koreplugin")
                 for abi in sorted(policy["sha256"])]
    return items, supported, policy


def prepare(stage):
    stage.mkdir(parents=True, exist_ok=True)
    with urllib.request.urlopen(MARKET_CATALOG, timeout=60) as response:
        catalog = json.load(response)
    index = {}
    for entry in catalog["entries"]:
        for version in entry["versions"]:
            index[(entry["id"], version["abi"], version["version"])] = version
    baseline_items, supported_items, policy = wanted_packages()
    for identity, abi, version, filename in baseline_items + supported_items:
        record = index.get((identity, abi, version))
        if record is None:
            raise SystemExit(f"Market catalog has no {identity} {abi} {version}")
        target = stage / filename
        if not (target.is_file() and sha256(target) == record["sha256"]):
            fetch(urljoin(MARKET_CATALOG, record["url"]), target)
        actual = sha256(target)
        if actual != record["sha256"] or target.stat().st_size != record["size"]:
            raise SystemExit(f"Market package mismatch: {filename}")
        print(f"verified {filename} ({record['size']} bytes)")
    for identity, abi, version, filename in supported_items:
        if sha256(stage / filename) != policy["sha256"][abi]:
            raise SystemExit(f"Supported UI pin mismatch: {filename}")
    state_target = stage / "mobile-release-state.json"
    state_target.write_bytes(STATE_FILE.read_bytes())
    return baseline_items, supported_items, policy


def release_assets(repo, tag):
    result = subprocess.run(
        ["gh", "release", "view", tag, "--repo", repo, "--json", "assets,isDraft"],
        capture_output=True, text=True)
    if result.returncode != 0:
        return None
    payload = json.loads(result.stdout)
    if payload.get("isDraft"):
        raise SystemExit(f"Release {tag} exists as a draft; publish or delete it first")
    return {asset["name"] for asset in payload["assets"]}


def create_release(repo, tag, title, notes, files):
    existing = release_assets(repo, tag)
    expected = {path.name for path in files}
    if existing is not None:
        if expected <= existing:
            print(f"release {tag} already seeded ({len(existing)} assets), skipping")
            return
        raise SystemExit(f"Release {tag} exists but is missing {sorted(expected - existing)}")
    subprocess.run(
        ["gh", "release", "create", tag, *[str(path) for path in files],
         "--repo", repo, "--target", os.environ.get("GITHUB_SHA", "yanplay-sovereign"),
         "--title", title, "--notes", notes],
        check=True)
    print(f"created release {tag} with {len(files)} assets")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stage", type=Path, required=True)
    parser.add_argument("--prepare-only", action="store_true",
                        help="download and verify packages without creating releases")
    arguments = parser.parse_args()
    baseline_items, supported_items, policy = prepare(arguments.stage)
    if arguments.prepare_only:
        print("prepare-only: packages verified, no releases created")
        return
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if not repo:
        raise SystemExit("GITHUB_REPOSITORY is required to create releases")
    stage = arguments.stage
    # Supported UI first, baseline last so it is the newest product release.
    create_release(
        repo, policy["release"], f"YanPlay supported UI {policy['version']}",
        "Pinned supported-UI originals restored by Actions baseline recovery. "
        "Seeded byte-for-byte from the public YanPlay market.",
        [stage / filename for _, _, _, filename in supported_items])
    create_release(
        repo, BASELINE_TAG, "YanPlay 1.1.22 component baseline (seed)",
        "Local-packaging baseline seeded for Actions incremental releases: "
        "mobile-release-state.json plus every baseline plugin (both ABIs) and the host APK, "
        "copied byte-for-byte from the public YanPlay market and SHA-256 verified.",
        [stage / "mobile-release-state.json"] + [stage / filename for _, _, _, filename in baseline_items])


if __name__ == "__main__":
    main()
