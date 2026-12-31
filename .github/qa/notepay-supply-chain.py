"""Read-only supply-chain pilot. No app data, signing inputs or remote writes."""
import argparse
import hashlib
import json
import re
import subprocess
import tempfile
import threading
import urllib.request
import zipfile
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

FLAVORS = ("fullReleaseRuntimeClasspath", "playReleaseRuntimeClasspath")
# Independently reviewed https://gradle.org/release-checksums/#9.5.0
WRAPPER_URL = "https://services.gradle.org/distributions/gradle-9.5.0-bin.zip"
DISTRIBUTION_SHA = "553c78f50dafcd54d65b9a444649057857469edf836431389695608536d6b746"
# The existing JAR is the official identical Gradle 9.0.0 / 9.1.0 bootstrapper.
WRAPPER_JAR_SHA = "76805e32c009c0cf0dd5d206bddc9fb22ea42e84db904b764f3047de095493f3"
OSV_URL = "https://api.osv.dev/v1/querybatch"
COORDINATE = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.+~-]{0,119}(?::[A-Za-z0-9_][A-Za-z0-9_.+~-]{0,119}){2}")
ADVISORY_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,99}")
ACTION_REF = re.compile(r"^\s*(?:-\s+)?uses:\s*['\"]?([\w./-]+)@([\w./-]+)", re.M)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_wrapper(root):
    dirname = root / "gradle/wrapper"
    properties = {}
    for line in (dirname / "gradle-wrapper.properties").read_text(encoding="ascii").splitlines():
        if not line.strip() or line.startswith(("#", "!")):
            continue
        key, sep, value = line.partition("=")
        if not sep or not re.fullmatch("[A-Za-z0-9]+", key) or key in properties or value.endswith("\\"):
            raise ValueError("Ambiguous wrapper properties; stop before Gradle")
        properties[key] = value.replace(r"\:", ":")
    if properties.get("distributionUrl") != WRAPPER_URL or properties.get("distributionSha256Sum") != DISTRIBUTION_SHA:
        raise ValueError("Wrapper ZIP URL or SHA-256 is not the reviewed Gradle distribution")
    if any(properties.get(key) != value for key, value in {
        "distributionBase": "GRADLE_USER_HOME", "distributionPath": "wrapper/dists",
        "zipStoreBase": "GRADLE_USER_HOME", "zipStorePath": "wrapper/dists", "validateDistributionUrl": "true",
    }.items()):
        raise ValueError("Wrapper cache or URL validation settings differ from the reviewed policy")
    if digest(dirname / "gradle-wrapper.jar") != WRAPPER_JAR_SHA:
        raise ValueError("Wrapper JAR SHA-256 is not the reviewed bootstrapper")
    print("PASS: checked-in wrapper JAR and configured distribution SHA-256 match reviewed Gradle releases")


def load_graph(path):
    data = json.loads(path.read_text())
    for flavor in FLAVORS:
        graph = data["graphs"][flavor]
        components = graph["components"]
        if not components or len(set(components)) != len(components) or any(not COORDINATE.fullmatch(c) for c in components):
            raise ValueError("Invalid or empty Maven graph; inventory incomplete")
        if not graph["edges"] or any(
            (edge["from"] != ":app" and edge["from"] not in components) or edge["to"] not in components
            or not isinstance(edge["constraint"], bool)
            for edge in graph["edges"]
        ):
            raise ValueError("Invalid dependency edges; inventory incomplete")
    return data


def difference(base, candidate):
    return {
        flavor: {
            "added": sorted(set(candidate["graphs"][flavor]["components"]) - set(base["graphs"][flavor]["components"])),
            "removed": sorted(set(base["graphs"][flavor]["components"]) - set(candidate["graphs"][flavor]["components"])),
        }
        for flavor in FLAVORS
    }


def osv_lookups(coordinates, lookup=None):
    def request(queries):
        req = urllib.request.Request(OSV_URL, json.dumps({"queries": queries}).encode(),
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=25) as response:
            return json.loads(response.read(4 * 1024 * 1024 + 1))

    request = lookup or request
    results = {}
    for offset in range(0, len(coordinates), 100):
        batch = coordinates[offset:offset + 100]
        hits = {coordinate: set() for coordinate in batch}
        pending = []
        for coordinate in batch:
            group, artifact, version = coordinate.split(":")
            pending.append((coordinate, {"package": {"ecosystem": "Maven", "name": f"{group}:{artifact}"},
                                         "version": version}))
        for _ in range(10):
            if not pending:
                break
            replies = request([entry[1] for entry in pending])["results"]
            if not isinstance(replies, list) or len(replies) != len(pending) or not all(isinstance(r, dict) for r in replies):
                raise ValueError("Incomplete OSV response")
            continuation = []
            for (coordinate, query), reply in zip(pending, replies, strict=True):
                for entry in reply.get("vulns", []):
                    vid = entry["id"]
                    if not ADVISORY_ID.fullmatch(vid):
                        raise ValueError("Unexpected OSV advisory ID")
                    hits[coordinate].add(vid)
                if reply.get("next_page_token"):
                    continuation.append((coordinate, query | {"page_token": reply["next_page_token"]}))
            pending = continuation
        if pending:
            raise ValueError("OSV pagination incomplete")
        results.update({coordinate: sorted(ids) for coordinate, ids in hits.items() if ids})
    return results


def workflow_inventory(root):
    items = []
    for filename in sorted((root / ".github/workflows").glob("*.y*ml")):
        if not re.fullmatch(r"[A-Za-z0-9_.-]+\.ya?ml", filename.name):
            continue
        body = filename.read_text()
        references = ACTION_REF.findall(body)
        items.append({
            "file": filename.name,
            "contents_write_signal": bool(re.search(r"^\s*contents:\s*write\b", body, re.M)),
            "other_write_signal": bool(re.search(r"^\s*(?:write-all|[\w-]+:\s+write)\b", body, re.M)),
            "secret_context_signal": bool(re.search(r"\bsecrets\s*[.\[]|secrets:\s*inherit\b", body)),
            "unpinned_action_refs": sorted({f"{repo}@{ref}" for repo, ref in references
                                            if not re.fullmatch(r"[a-f0-9]{40}", ref)}),
        })
    return items


def report(args):
    data = load_graph(args.candidate)
    counts = {flavor: len(data["graphs"][flavor]["components"]) for flavor in FLAVORS}
    delta = difference(load_graph(args.baseline), data) if args.baseline else None
    report_data = {"selected_counts": counts, "dependency_delta": delta,
                   "repositories": data["repositories"], "workflow_text_signals": workflow_inventory(Path.cwd()),
                   "osv_status": "not_run", "advisories": {}}
    failed = False
    if args.osv:
        coordinates = sorted({c for flavor in FLAVORS for c in data["graphs"][flavor]["components"]})
        try:
            results = osv_lookups(coordinates)
            report_data["advisories"] = {
                c: {"ids": ids, "selected_in": [f for f in FLAVORS if c in data["graphs"][f]["components"]]}
                for c, ids in results.items()
            }
            report_data["osv_status"] = "complete"
        except (OSError, ValueError, KeyError, TypeError):
            report_data["osv_status"] = "incomplete"
            failed = True
    args.output.write_text(json.dumps(report_data, indent=2, sort_keys=True) + "\n")
    summary = ["## NotePay dependency inventory (report-only)", ""]
    for flavor, count in counts.items():
        summary.append(f"- `{flavor}`: {count} selected Maven components.")
        if delta is not None:
            summary.append(f"  - vs base: +{len(delta[flavor]['added'])}, −{len(delta[flavor]['removed'])}.")
    summary += ["", f"OSV: **{report_data['osv_status']}**. A match is not proof of reachability."]
    for coordinate, entry in report_data["advisories"].items():
        summary.append(f"- `{coordinate}` in {', '.join(entry['selected_in'])}: "
                       + ", ".join(f"[{vid}](https://osv.dev/vulnerability/{vid})" for vid in entry["ids"]))
    args.summary.write_text("\n".join(summary) + "\n")
    if failed:
        print("::warning::OSV inventory is incomplete; do not interpret this as zero findings")
    elif report_data["advisories"]:
        print(f"::warning::OSV matched {len(report_data['advisories'])} selected components; triage by variant")
    return 1 if failed else 0


def gradle_fixture(wrapper):
    # Run binary verification against our own disposable HTTP Maven fixture, not app libraries.
    # The URI is loopback-only, and no real artifact or infrastructure is modified.
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        maven = root / "repository"
        artifact = maven / "qa/fixture/1/fixture-1.jar"
        artifact.parent.mkdir(parents=True)
        with zipfile.ZipFile(artifact, "w") as output:
            output.writestr(zipfile.ZipInfo("marker.txt", (2020, 1, 1, 0, 0, 0)), "approved fixture\n")
        expected = digest(artifact)

        class Handler(SimpleHTTPRequestHandler):
            def __init__(self, *args, **kwargs):
                super().__init__(*args, directory=maven, **kwargs)

            def log_message(self, *_):
                pass

        def run(label, must_pass):
            project = root / label
            (project / "gradle").mkdir(parents=True)
            server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            with server:
                thread.start()
                try:
                    (project / "settings.gradle").write_text("rootProject.name = 'verification-fixture'\n")
                    (project / "build.gradle").write_text(f"""
repositories {{
  maven {{
    url = uri('http://127.0.0.1:{server.server_port}')
    allowInsecureProtocol = true
    metadataSources {{ artifact() }}
  }}
}}
configurations {{ fixture }}
dependencies {{ fixture 'qa:fixture:1' }}
tasks.register('verifyFixture') {{ doLast {{ assert configurations.fixture.files.size() == 1 }} }}
""")
                    (project / "gradle/verification-metadata.xml").write_text(f"""
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification">
  <configuration><verify-metadata>true</verify-metadata><verify-signatures>false</verify-signatures></configuration>
  <components><component group="qa" name="fixture" version="1"><artifact name="fixture-1.jar">
    <sha256 value="{expected}" origin="Controlled local test artifact"/>
  </artifact></component></components>
</verification-metadata>
""".strip())
                    outcome = subprocess.run(["java", "-cp", str(wrapper), "org.gradle.wrapper.GradleWrapperMain",
                                              "--no-daemon", "--console=plain", "--refresh-dependencies",
                                              "--dependency-verification=strict", "verifyFixture"],
                                             cwd=project, capture_output=True, text=True, timeout=200)
                    output = outcome.stdout + outcome.stderr
                    if must_pass and (outcome.returncode or "BUILD SUCCESSFUL" not in output):
                        raise ValueError("Clean Gradle verification fixture failed: " + output[-3500:])
                    if not must_pass:
                        reports = list(project.glob("build/reports/dependency-verification/*/dependency-verification-report.html"))
                        report_text = reports[0].read_text() if len(reports) == 1 else ""
                        if (not outcome.returncode or "Dependency verification failed" not in output
                                or "fixture-1.jar (qa:fixture:1)" not in output
                                or expected not in report_text or digest(artifact) not in report_text):
                            raise ValueError("Changed fixture did not fail for expected checksum mismatch: " + output[-3500:])
                    print(f"PASS: Gradle strict fixture {label}")
                finally:
                    server.shutdown()
                    thread.join()

        run("approved", True)
        with zipfile.ZipFile(artifact, "a") as output:
            output.writestr(zipfile.ZipInfo("changed.txt", (2020, 1, 1, 0, 0, 0)), "changed fixture\n")
        run("checksum-mismatch", False)


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("wrapper").add_argument("root", type=Path)
    commands.add_parser("fixture").add_argument("root", type=Path)
    reporter = commands.add_parser("report")
    reporter.add_argument("candidate", type=Path)
    reporter.add_argument("--baseline", type=Path)
    reporter.add_argument("--output", required=True, type=Path)
    reporter.add_argument("--summary", required=True, type=Path)
    reporter.add_argument("--osv", action="store_true")
    args = parser.parse_args()
    try:
        if args.command in ("wrapper", "fixture"):
            verify_wrapper(args.root)
            if args.command == "fixture":
                gradle_fixture((args.root / "gradle/wrapper/gradle-wrapper.jar").resolve())
            return 0
        return report(args)
    except (ValueError, OSError, subprocess.TimeoutExpired) as error:
        raise SystemExit(str(error))


if __name__ == "__main__":
    raise SystemExit(main())
