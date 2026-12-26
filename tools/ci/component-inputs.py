#!/usr/bin/env python3
"""Per-component build-input fingerprints for one-build release planning.

package-mobile.ps1 used to build once to learn which components changed,
bump their versions, then build again so the new versions are embedded.
These fingerprints predict the changed set from the working tree instead:
plan versions first, build once, then verify with the existing content
fingerprints. A missed prediction still falls back to the second build,
so this only ever needs to be conservative, never perfect.

File ownership mirrors SealMobileApk.classCapability/capability in
tools/mobile-protection.gradle. Shared build configuration is assigned to
every component. Packaging scripts themselves are excluded: they do not
enter the APK, and the post-build content check catches any real effect.
"""
import argparse
import hashlib
import importlib.util
import json
import re
from pathlib import Path


INPUT_SCHEME = "component-inputs-v1"
ALL_ABIS = ("arm64-v8a", "armeabi-v7a")
# Trees that never enter the APK.
EXCLUDED_PREFIXES = ("dist/", "build/", "docs/", "website/", "website-domain/",
                     ".github/", "tools/ci/", "tools/nodeprojects-sdk/",
                     "tools/media3-import/")
EXCLUDED_FILES = {"README.md", "LICENSE", "NOTICE", "kiju.png",
                  "tools/package-mobile.ps1", "tools/package-py64.ps1",
                  "tools/gen-changelog.ps1", "tools/device-shot.ps1",
                  "tools/vendor_mobile_media3.py", "tools/update-node-web-libs.mjs",
                  "tools/quickjs-http.test.cjs", "tools/node-runtime-cache.test.cjs",
                  "tools/generate-mobile-playback-fixtures.py", "tools/build-libnode.sh"}
# Configuration that can change any component's output.
SHARED_FILES = {"build.gradle", "settings.gradle", "gradle.properties",
                "app-mobile/build.gradle", "app-mobile/proguard-rules.pro",
                "tools/mobile-protection.gradle"}
SOURCE = re.compile(r"\.(?:java|kt)$")
PACKAGE = re.compile(r"\bpackage\s+([\w.]+)")
DECLARED = re.compile(r"\b(?:class|interface|object|enum)\s+(\w+)")
ARCHITECTURE = re.compile(r"(?:^|[/.-])(arm64-v8a|armeabi-v7a|x86_64)(?=[/.-]|$)")


def load_plugin_inputs():
    spec = importlib.util.spec_from_file_location(
        "plugin_inputs", Path(__file__).with_name("plugin-inputs.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def class_capability(name):
    """Mirror of SealMobileApk.classCapability (tools/mobile-protection.gradle)."""
    if name.startswith("com.github.tvbox.osc.mobile.plugins.BuiltinMobileUiPlugin"):
        return "ui"
    if name.startswith("com.github.tvbox.osc.mobile.plugins."):
        return "host"
    if name.startswith("com.github.tvbox.osc.mobile.ui.theme."):
        return "host"
    if name.startswith("com.github.tvbox.osc.mobile.extension."):
        return "host"
    if name.startswith("com.github.tvbox.osc.mobile.node.projects.api."):
        return "host"
    if name.startswith(("com.github.tvbox.osc.mobile.security.",
                        "com.github.tvbox.osc.mobile.bootstrap.",
                        "com.github.tvbox.osc.mobile.MainActivity",
                        "com.github.tvbox.osc.mobile.MobileApp",
                        "com.github.tvbox.osc.mobile.BuildConfig")):
        return "host"
    if name.startswith(("com.github.tvbox.osc.mobile.node.NodeJsSpiderService",
                        "com.github.tvbox.osc.mobile.node.NodePlugin",
                        "com.github.tvbox.osc.mobile.node.NodeServiceState",
                        "com.github.tvbox.osc.mobile.node.NodePhase")):
        return "host"
    if name.startswith(("com.github.tvbox.osc.mobile.node.NodeJsApi",
                        "com.github.tvbox.osc.mobile.node.NodeUiEvents",
                        "com.github.tvbox.osc.mobile.node.NodeSpiderRegistry",
                        "com.github.tvbox.osc.mobile.node.NodeConfigNavigation")):
        return "ui"
    if name.startswith("com.github.tvbox.osc.mobile.node."):
        return "node"
    extension = re.match(r"com\.github\.tvbox\.osc\.mobile\.ext\.([a-z][a-z0-9]{0,39})\.", name)
    if extension:
        return extension.group(1)
    if name.startswith("com.github.tvbox.osc.mobile."):
        return "ui"
    if name.startswith(("com.chaquo.", "com.undcover.freedom.pyramid.")) \
            or name == "com.github.catvod.crawler.pyLoader":
        return "python"
    if name.startswith(("com.whl.quickjs.", "com.github.catvod.crawler.js.")) \
            or name == "com.github.catvod.crawler.JsLoader":
        return "quickjs"
    if name.startswith(("com.github.catvod.crawler.JarLoader",
                        "com.github.catvod.crawler.ProtectedInitJar")):
        return "java"
    if name.startswith("androidx.media3.common."):
        return "host"
    if name.startswith("androidx.media3.ui."):
        return "ui"
    if name.startswith(("androidx.media3.", "xyz.doikki.videoplayer.exo.",
                        "com.github.tvbox.osc.player.Exo")):
        return "media3"
    if name.startswith(("tv.danmaku.ijk.", "xyz.doikki.videoplayer.ijk.",
                        "com.github.tvbox.osc.player.Ijk")):
        return "ijk"
    if name.startswith(("dev.jdtech.mpv.", "xyz.doikki.videoplayer.mpv.",
                        "com.github.tvbox.osc.player.Mpv")):
        return "mpv"
    return "host"


def path_capability(path):
    """Mirror of SealMobileApk.capability for non-class APK entries, by source path."""
    name = Path(path).name
    if name == "libandroidx.graphics.path.so":
        return "ui"
    if "/assets/chaquopy/" in path or re.search(r"(python|chaquopy).*\.so$", name):
        return "python"
    if "/assets/nodejs/" in path or re.fullmatch(r"libnode(\.so|_bridge\.so|_runner\.so|_project_bridge\.so)", name):
        return "node"
    if "/assets/js/" in path or re.search(r"quickjs.*\.so$", name):
        return "quickjs"
    if re.fullmatch(r"(libmpv|libmpvjni|libmpvcxx_shr|libmv[^/]*|libmw[^/]*)\.so", name):
        return "mpv"
    if re.fullmatch(r"(libav[^/]*|libsw[^/]*|libffmpegJNI|librtmp-jni|libkoreDovi)\.so", name):
        return "media3"
    if re.fullmatch(r"(libijk[^/]*|libplayer)\.so", name):
        return "ijk"
    if "/assets/licenses/" in path or "/assets/dexopt/" in path:
        return "host"
    if "/assets/" in path:
        return "ui"
    return "host"


def owners(snapshot, path, components):
    """Component ids whose output this file can change; 'all' means every component."""
    if path in SHARED_FILES or path.startswith("gradle/wrapper/"):
        return {"all"}
    if path == "tools/plugin-api/versions.json":
        return {"all"}  # api numbers are embedded in host catalog and manifests
    if path.startswith("tools/plugin-api/"):
        return set()  # supported-ui pin etc. affect checks, not content
    if path.startswith("app-mobile/src/main/cpp/"):
        return {"all"}  # guard library is bound into every plugin package
    if re.search(r"(?:^|/)(?:build\.gradle|consumer-rules\.pro|proguard[^/]*\.pro)$", path):
        return {"all"}  # dependency/keep changes can move classes between partitions
    if "/src/androidTest/" in path or "/src/test/" in path:
        return set()
    if SOURCE.search(path) and "/src/" in path:
        try:
            code = snapshot.text(path)
        except (UnicodeDecodeError, KeyError):
            return {"all"}
        match = PACKAGE.search(code)
        if not match:
            return {"all"}
        package = match[1]
        names = {Path(path).stem} | set(DECLARED.findall(code))
        return {class_capability(package + "." + name) for name in names}
    if path.startswith("pyramid/src/python/") or path == "pyramid/requirements-lock.txt":
        return {"python"}
    if path.startswith("app-mobile/src/main/res/"):
        return {"host", "ui"}  # resources ship in the host; UI binds their ids
    if path == "app-mobile/src/main/AndroidManifest.xml":
        return {"host"}
    extension = re.search(r"/mobile/ext/([a-z][a-z0-9]{0,39})/plugin\.properties$", path)
    if extension:
        return {extension.group(1)}
    if path.startswith("third_party/libdovi/"):
        return {"media3"}
    if path.startswith("core/libs/") or path.startswith("core/schemas/"):
        return {"host"}
    return {path_capability(path)}


def fingerprint_components(root, components):
    """Return {'host': fp, '<id>/<abi>': fp} for the given plugin component ids."""
    inputs = load_plugin_inputs()
    snapshot = inputs.Snapshot(root)
    paths = sorted(path for path in snapshot.paths
                   if path not in EXCLUDED_FILES
                   and not path.startswith(EXCLUDED_PREFIXES)
                   and not path.endswith((".md", ".txt")) or path in SHARED_FILES)
    # Text assets under src/ do enter the APK; only repo-level docs were dropped above.
    paths = sorted(set(paths) | {path for path in snapshot.paths
                                 if "/src/" in path and path.endswith(".txt")
                                 and "/src/androidTest/" not in path and "/src/test/" not in path})
    snapshot.preload(path for path in paths if SOURCE.search(path))
    per_component = {component: {} for component in ["host"] + list(components)}
    for path in paths:
        if not (root / path).is_file():
            continue
        file_owners = owners(snapshot, path, components)
        if "all" in file_owners:
            file_owners = set(per_component)
        abis = set(ARCHITECTURE.findall(path))
        for owner in file_owners:
            if owner not in per_component:
                per_component[owner] = {}
            for abi in ALL_ABIS:
                if abis and abi not in abis:
                    continue
                # plugin-inputs digest() is abi-aware for native provenance files.
                per_component[owner].setdefault(abi, {})[path] = snapshot.digest(path, abi)
    result = {}
    for owner, by_abi in per_component.items():
        if owner == "host":
            merged = {}
            for abi in ALL_ABIS:
                merged.update(by_abi.get(abi, {}))
            result["host"] = digest_inputs(merged)
        else:
            for abi in ALL_ABIS:
                result[f"{owner}/{abi}"] = digest_inputs(by_abi.get(abi, {}))
    return result


def digest_inputs(files):
    return hashlib.sha256(json.dumps(
        {"scheme": INPUT_SCHEME, "inputs": files},
        sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--components", default="ui,java,python,node,quickjs,media3,ijk,mpv")
    args = parser.parse_args()
    result = fingerprint_components(args.root.resolve(),
                                    [c for c in args.components.split(",") if c])
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
