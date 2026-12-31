#!/usr/bin/env python3
"""Inventory exact unsigned release packages; report metadata, not rights clearance."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import runpy
import subprocess
import sys
import zipfile

FLAVORS = ("fullReleaseRuntimeClasspath", "playReleaseRuntimeClasspath")
SOURCE_ROOT = "app/src/main/"
FONT_NAMES = ("inter_variable.ttf", "fraunces_variable.ttf")
VECTOR_NAME = "ic_google_logo.xml"
DOC_NAMES = ("docs/THIRD_PARTY_NOTICES.md", "docs/licenses/Inter-v4.1-OFL.txt")
UNRESOLVED_SOURCE = "app/src/main/java/com/notepay/core/designsystem/component/button/SeasonalAccent.kt"
GENERATED_SOURCES = (
    "app/src/main/java/com/notepay/core/designsystem/util/VietQrCardRenderer.kt",
    "app/src/main/java/com/notepay/core/designsystem/component/qr/BrandedVietQrCard.kt",
    "app/src/main/java/com/notepay/core/designsystem/util/VietQrGenerator.kt",
    "app/src/test/java/com/notepay/ui/VietQrGeneratorTest.kt",
)
LOGO_PATH = re.compile(r"vietqr/logos/[A-Za-z0-9_-]{1,48}\.png")
SAFE_ENTRY = re.compile(r"[A-Za-z0-9_./+\-]{1,180}")
NOTICE_TOKEN = re.compile(
    r"(?:^|[_.-])(?:licenses?|licences?|notices?|copyright|copying|attribution|oss_licenses)(?:$|[_.-])",
    re.I,
)
MAX_MEMBER = 32 * 1024 * 1024
MAX_ARCHIVE_UNCOMPRESSED = 1024 * 1024 * 1024
MAX_ENTRIES = 20000
MAX_GRAPH = 4 * 1024 * 1024
COMPILED_LINE = re.compile(
    r"^PASS: (apk|aab) unsigned, identity and merged manifest security checked; "
    r"exported=(\d+), providers=(\d+); SHA-256=([0-9a-f]{64})$", re.M
)
EXPECTED_COMPILED = (("apk", "11", "4"), ("apk", "10", "4"), ("aab", "10", "4"))


class InventoryError(Exception):
    """Fixed reason only; never echo arbitrary archive paths, values or tool output."""


def require(condition, reason):
    if not condition:
        raise InventoryError(reason)


def digest_stream(stream, limit):
    h = hashlib.sha256()
    size = 0
    while chunk := stream.read(1024 * 1024):
        size += len(chunk)
        require(size <= limit, "Inventory input exceeds size limit")
        h.update(chunk)
    return {"sha256": h.hexdigest(), "bytes": size}


def digest_file(path, limit=MAX_MEMBER):
    require(path.is_file() and not path.is_symlink(), "Inventory source missing or unsafe")
    require(path.stat().st_size <= limit, "Inventory input exceeds size limit")
    with path.open("rb") as stream:
        return digest_stream(stream, limit)


def read_text(path, limit):
    require(path.is_file() and not path.is_symlink(), "Inventory input missing or unsafe")
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    require(len(data) <= limit, "Inventory input exceeds size limit")
    return data.decode("utf-8")


def source_inventory(root):
    assets = root / SOURCE_ROOT / "assets"
    manifest = assets / "vietqr/banks.json"
    data = json.loads(read_text(manifest, MAX_GRAPH))
    paths = [row["logoAssetPath"] for row in data["banks"]]
    require(paths and len(set(paths)) == len(paths)
            and all(isinstance(path, str) and LOGO_PATH.fullmatch(path) for path in paths),
            "Unexpected bank manifest logo paths")
    found = sorted(path.relative_to(assets).as_posix() for path in (assets / "vietqr/logos").glob("*.png"))
    require(sorted(paths) == found, "Bank manifest and source logos differ")
    bank_assets = {f"assets/{path}": digest_file(assets / path) for path in sorted(paths)}
    bank_assets["assets/vietqr/banks.json"] = digest_file(manifest)
    fonts = {name: digest_file(root / SOURCE_ROOT / "res/font" / name) for name in FONT_NAMES}
    vector = digest_file(root / SOURCE_ROOT / "res/drawable" / VECTOR_NAME)
    docs = {name: digest_file(root / name) for name in DOC_NAMES}
    generated = {name: digest_file(root / name) for name in GENERATED_SOURCES}
    return {"bank_assets": bank_assets, "fonts": fonts, "google_vector_source": vector,
            "notice_documents": docs, "generated_qr_sources": generated,
            "unresolved_source": {UNRESOLVED_SOURCE: digest_file(root / UNRESOLVED_SOURCE)}}


def sanitized_graph(root, graph_file):
    # Reuse the existing resolved-runtime graph validator; do not perform a new OSV lookup.
    require(graph_file.is_file() and not graph_file.is_symlink()
            and graph_file.stat().st_size <= MAX_GRAPH, "Resolved graph missing or oversized")
    loader = runpy.run_path(str(root / ".github/qa/notepay-supply-chain.py"))
    data = loader["load_graph"](graph_file)
    require(set(data["graphs"]) == set(FLAVORS), "Unexpected resolved graph variants")
    graphs = {}
    for flavor in FLAVORS:
        graph = data["graphs"][flavor]
        require(set(graph) == {"components", "edges"}
                and all(set(edge) == {"from", "to", "constraint"} for edge in graph["edges"]),
                "Unexpected resolved graph fields")
        edges = [(edge["from"], edge["to"], edge["constraint"]) for edge in graph["edges"]]
        require(len(set(edges)) == len(edges), "Duplicate resolved graph edges")
        graphs[flavor] = {"components": graph["components"], "edges": graph["edges"]}
    repositories = {}
    approved = {"https://dl.google.com/dl/android/maven2", "https://dl.google.com/android/maven2",
                "https://repo.maven.apache.org/maven2", "https://plugins.gradle.org/m2",
                "UNREVIEWED_NON_MAVEN", "UNREVIEWED_MAVEN_URL"}
    require(set(data["repositories"]) == {"plugins", "dependencies", "buildscript", "project"},
            "Unexpected repository inventory fields")
    for key, values in data["repositories"].items():
        require(isinstance(values, list) and all(value in approved for value in values),
                "Unexpected repository inventory values")
        repositories[key] = values
    return {"input_sha256": digest_file(graph_file, MAX_GRAPH)["sha256"],
            "repositories": repositories, "graphs": graphs}


def normal_entry(name, kind):
    require(name and not name.startswith("/") and "\\" not in name and "\x00" not in name,
            "Unsafe package entry name")
    parts = name.split("/")
    require(all(part not in {"", ".", ".."} for part in parts), "Unsafe package entry path")
    if kind == "aab":
        if not name.startswith("base/"):
            return name
        name = name[5:]
        if name.startswith("root/"):
            name = name[5:]
    return name


def entry_identity(name):
    # Exact names only for bounded simple package paths; never echo arbitrary strings.
    return ({"entry": name} if SAFE_ENTRY.fullmatch(name)
            else {"entry_name_sha256": hashlib.sha256(name.encode("utf-8")).hexdigest()})


def notice_candidate(name):
    path = PurePosixPath(name)
    if any(part.lower() in {"licenses", "licences", "notices", "third_party", "third-party"}
           for part in path.parts[:-1]):
        return True
    if NOTICE_TOKEN.search(path.name):
        return True
    return ("META-INF" in path.parts and path.name.upper() in
            {"AL2.0", "ASL2.0", "LGPL2.1", "GPL2.0", "GPL3.0", "MIT", "BSD", "DEPENDENCIES"})


def archive_inventory(archive, kind, sources, google_declared):
    entries = [item for item in archive.infolist() if not item.is_dir()]
    require(entries and len(entries) <= MAX_ENTRIES
            and sum(item.file_size for item in entries) <= MAX_ARCHIVE_UNCOMPRESSED,
            "Package inventory exceeds bounds")
    names = [item.filename for item in entries]
    require(len(set(names)) == len(names), "Duplicate package entries")
    mapped = {}
    for item in entries:
        name = normal_entry(item.filename, kind)
        require(name not in mapped, "Ambiguous normalized package entries")
        mapped[name] = item
    manifest = "AndroidManifest.xml" if kind == "apk" else "base/manifest/AndroidManifest.xml"
    require(manifest in names, "Compiled package manifest missing")

    hashes = {}
    def content(name):
        if name not in hashes:
            item = mapped[name]
            require(item.file_size <= MAX_MEMBER, "Relevant package entry exceeds size limit")
            with archive.open(item) as stream:
                hashes[name] = digest_stream(stream, MAX_MEMBER)
            require(hashes[name]["bytes"] == item.file_size, "Package entry size mismatch")
        return hashes[name]

    banks = []
    for name, expected in sources["bank_assets"].items():
        actual = content(name) if name in mapped else None
        banks.append({"entry": name, "source": expected,
                      "package": {**entry_identity(mapped[name].filename), **actual} if actual else None,
                      "exact_source_match": actual == expected})
    unexpected_banks = sorted(name for name in mapped if name.startswith("assets/vietqr/logos/")
                              and name not in sources["bank_assets"])
    for name in unexpected_banks:
        require(LOGO_PATH.fullmatch(name.removeprefix("assets/")), "Unexpected bank asset entry name")

    fonts = {}
    for filename, expected in sources["fonts"].items():
        named_path = f"res/font/{filename}"
        matches = []
        # Content match survives resource-path renaming; do not infer by name alone.
        for name, item in mapped.items():
            if item.file_size == expected["bytes"] and content(name) == expected:
                matches.append({**entry_identity(item.filename), **expected})
        named = ({**entry_identity(mapped[named_path].filename), **content(named_path)}
                 if named_path in mapped else None)
        fonts[filename] = {"source": expected, "named_entry": named,
                           "exact_content_matches": sorted(matches, key=lambda value: json.dumps(value, sort_keys=True))}
    docs = sources["notice_documents"]
    notices = []
    exact_docs = {doc: [] for doc in docs}
    notice_names = set()
    for name, item in mapped.items():
        if notice_candidate(name):
            notice_names.add(name)
        if any(item.file_size == value["bytes"] for value in docs.values()):
            actual = content(name)
            for doc, expected in docs.items():
                if actual == expected:
                    exact_docs[doc].append({**entry_identity(item.filename), **actual})
                    notice_names.add(name)
    for name in sorted(notice_names):
        notices.append({**entry_identity(mapped[name].filename), **content(name)})
    vector_named = f"res/drawable/{VECTOR_NAME}"
    return {
        "bank_assets": banks,
        "unexpected_bank_assets": [{"entry": name, **content(name)} for name in unexpected_banks],
        "fonts": fonts,
        "google_vector": {
            "compiled_resource_declared": google_declared,
            "named_package_entry": ({**entry_identity(mapped[vector_named].filename), **content(vector_named)}
                                    if vector_named in mapped else None),
            "mapping_limit": "compiled XML differs from source; if renamed, named-entry absence is not proof of resource absence",
        },
        "notice_candidates": notices,
        "exact_notice_document_matches": exact_docs,
        "notice_limit": "name/content inventory only; no conclusion about transformed/in-app notice text or legal sufficiency",
    }


def verify_compiled_report(report, packages):
    lines = COMPILED_LINE.findall(report)
    require(tuple(line[:3] for line in lines) == EXPECTED_COMPILED,
            "Compiled security report package checks missing or ambiguous")
    require([line[3] for line in lines] == [package["sha256"] for package in packages],
            "Package bytes differ from compiled security verification")


def probe_google(aapt, bundletool, path, kind, package):
    if kind == "apk":
        result = subprocess.run([str(aapt), "dump", "resources", str(path)], capture_output=True,
                                text=True, errors="replace", timeout=120)
        require(result.returncode == 0, "APK resource inventory command failed")
        pattern = r"^\s*(?:spec )?resource (0x[0-9a-fA-F]{8}) ([A-Za-z0-9_.]+):drawable/ic_google_logo(?=[:\s]|$)"
        ids = {ident for ident, owner in re.findall(pattern, result.stdout, re.M)
               if owner in {package, "com.notepay"}}
        # Ensure this is a recognized actual resource table even when the named vector is absent.
        require(re.search(r"^\s*(?:spec )?resource 0x[0-9a-fA-F]{8} [A-Za-z0-9_.]+:xml/file_paths(?=[:\s]|$)",
                          result.stdout, re.M) is not None, "APK resource table format unrecognized")
        require(len(ids) <= 1, "Ambiguous compiled Google vector resource")
        return "declared" if ids else "not_found_in_recognized_resource_table"
    result = subprocess.run(["java", "-jar", str(bundletool), "dump", "resources",
                             f"--bundle={path}", "--resource=drawable/ic_google_logo"],
                            capture_output=True, text=True, errors="replace", timeout=120)
    require(result.returncode == 0, "Bundle Google vector resource inventory command failed")
    packages = set(re.findall(r"^Package '([^']+)':\s*$", result.stdout, re.M))
    ids = re.findall(r"^\s*(0x[0-9a-fA-F]{8}) - drawable/ic_google_logo\s*$", result.stdout, re.M)
    require(packages == {package} and len(ids) == 1, "Bundle Google vector resource output unrecognized")
    return "declared"


def summarize(report):
    lines = ["# Unsigned release provenance inventory — DISTRIBUTION HOLD", "",
             f"Git SHA: `{report['git_sha']}`", "",
             "Exact same package bytes as the compiled security gate; hashes/metadata only. ",
             "No statement of license sufficiency, rights-holder permission or release readiness.", "",
             "| Artifact | Bank asset matches | Fonts exact | Notice candidates |",
             "|---|---:|---:|---:|"]
    for package in report["packages"]:
        rows = package["inventory"]
        matches = sum(row["exact_source_match"] for row in rows["bank_assets"])
        fonts = sum(bool(value["exact_content_matches"]) for value in rows["fonts"].values())
        lines.append(f"| {package['label']} | {matches}/{len(rows['bank_assets'])} | "
                     f"{fonts}/{len(rows['fonts'])} | {len(rows['notice_candidates'])} |")
    lines.extend(["", "Exact per-flavor graph and package/asset/notice hashes are in provenance JSON.",
                  "Notice filename or byte match is not proof of complete license coverage.",
                  "Generated VietQR/NAPAS marks are source/render behavior, not necessarily standalone package assets.",
                  "Remaining owner decisions: project license, Fraunces origin, bank/Google/VietQR/NAPAS marks, "
                  "ForumFlash source, resolved dependency terms and accessible notices.", ""])
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("root", "graph", "compiled-report", "full-apk", "play-apk", "play-aab",
                 "aapt", "bundletool", "output", "summary"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--git-sha", required=True)
    args = parser.parse_args()
    try:
        require(re.fullmatch(r"[0-9a-f]{40}", args.git_sha) is not None, "Invalid inventory commit")
        sources = source_inventory(args.root)
        graph = sanitized_graph(args.root, args.graph)
        inputs = (("full_apk", "apk", args.full_apk, "com.notepay.full"),
                  ("play_apk", "apk", args.play_apk, "com.notepay"),
                  ("play_aab", "aab", args.play_aab, "com.notepay"))
        packages = [{"label": label, "kind": kind, **digest_file(path, MAX_ARCHIVE_UNCOMPRESSED)}
                    for label, kind, path, _ in inputs]
        verify_compiled_report(read_text(args.compiled_report, MAX_GRAPH), packages)
        for package_row, (_, kind, path, owner) in zip(packages, inputs):
            declared = probe_google(args.aapt, args.bundletool, path, kind, owner)
            with zipfile.ZipFile(path) as archive:
                package_row["inventory"] = archive_inventory(archive, kind, sources, declared)
            require(digest_file(path, MAX_ARCHIVE_UNCOMPRESSED)["sha256"] == package_row["sha256"],
                    "Package bytes changed during inventory")
        report = {"git_sha": args.git_sha, "distribution_status": "HOLD",
                  "sources": sources, "runtime_graph": graph, "packages": packages}
        args.output.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        args.summary.write_text(summarize(report), encoding="utf-8")
        print("PASS: exact unsigned package provenance metadata recorded; distribution remains HOLD")
    except InventoryError as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError, TypeError, RuntimeError, AttributeError,
            ImportError, OverflowError, zipfile.BadZipFile, zipfile.LargeZipFile, subprocess.SubprocessError):
        print("FAIL: package provenance inventory incomplete", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
