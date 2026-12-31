"""Disposable, offline-timed Android Gradle cache pilot (issue #115)."""
import argparse
from collections import Counter
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
from statistics import median
import subprocess
import tempfile
import time
from urllib.parse import unquote, urlsplit
from zipfile import ZipFile

MODES = {
    "off": (False, False),
    "build": (False, True),
    "config": (True, False),
    "both": (True, True),
}
SCENARIOS = ("clean", "warm", "no-op", "compose", "room")
COMPOSE = "app/src/main/java/com/notepay/feature/transaction/component/TransactionItem.kt"
ENTITY = "app/src/main/java/com/notepay/data/local/entity/TransactionEntity.kt"
DATABASE = "app/src/main/java/com/notepay/data/local/NotePayDatabase.kt"
SCHEMAS = "app/schemas/com.notepay.data.local.NotePayDatabase"
TASK = re.compile(r"^> Task (:\S+)(?:[ \t]+(\S+))?$", re.MULTILINE)
SIGNATURE_METADATA = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC))$", re.I)


def change_once(text, before, after):
    if text.count(before) != 1:
        raise ValueError(f"Benchmark anchor changed: {before!r}; refresh the disposable fixture")
    return text.replace(before, after, 1)


@contextmanager
def temporary_change(path, before, after):
    original = path.read_bytes()
    path.write_text(change_once(original.decode("utf-8"), before, after), encoding="utf-8")
    try:
        yield
    finally:
        path.write_bytes(original)


def outputs(text):
    return {name: outcome or "EXECUTED" for name, outcome in TASK.findall(text)}


def phase_seconds(html, phase):
    match = re.search(rf"<td>{re.escape(phase)}</td>\s*<td[^>]*>([^<]+)</td>", html)
    if not match:
        raise ValueError(f"No {phase} duration in Gradle profile")
    duration = match[1]
    fields = re.fullmatch(r"(?:(\d+)h)?(?:(\d+)m)?(\d+(?:\.\d+)?)s", duration)
    if not fields:
        raise ValueError(f"Unexpected Gradle profile duration: {duration}")
    hours, minutes, seconds = fields.groups()
    return int(hours or 0) * 3600 + int(minutes or 0) * 60 + float(seconds)


def payload_digest(apk):
    """Normalized ZIP payload; verify the APK signature independently."""
    combined = hashlib.sha256()
    with ZipFile(apk) as archive:
        names = [
            item.filename for item in archive.infolist()
            if not item.is_dir() and not SIGNATURE_METADATA.fullmatch(item.filename)
        ]
        if len(names) != len(set(names)):
            raise ValueError("APK contains duplicate entries")
        for name in sorted(names):
            combined.update(name.encode("utf-8") + b"\0" + hashlib.sha256(archive.read(name)).digest())
    return combined.hexdigest()


def process_rss():
    # The bench runs alone on a GitHub-hosted Linux job. Count Gradle/Kotlin/JDK/AAPT
    # even when sibling or reparented daemons. This is RSS (shared pages may be double-counted).
    listing = subprocess.check_output(
        ["ps", "-u", str(os.getuid()), "-o", "comm=,rss="], text=True,
    )
    return sum(int(rss) for cmd, rss in map(str.split, listing.splitlines()) if cmd in {"java", "aapt2"})


def sdk_tool(sdk, name):
    def version(path):
        return (path.parent.name.count("-") == 0, tuple(map(int, re.findall(r"\d+", path.parent.name))))
    choices = list(sdk.glob(f"build-tools/*/{name}"))
    if not choices:
        raise ValueError(f"Missing Android build-tools executable {name}")
    return str(max(choices, key=version))


class Bench:
    def __init__(self, checkout, root, flavor):
        self.repo = root / "repo"
        self.repo.mkdir()
        self.root = root
        self.flavor = flavor
        self.rows = []
        self.errors = []
        self.reference = {}
        self.cert = None
        self.logs = 0
        archive = root / "source.tar"
        # No git metadata, untracked files, local.properties, or runner checkout credentials.
        self.sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=checkout, text=True).strip()
        with archive.open("wb") as handle:
            subprocess.run(["git", "archive", "HEAD"], stdout=handle, cwd=checkout, check=True)
        subprocess.run(["tar", "-xf", archive, "-C", self.repo], check=True)
        archive.unlink()
        for file in ("local.properties", "app/signing.properties", "app/google-services.json"):
            if (self.repo / file).exists():
                raise ValueError(f"Unexpected production/local input: {file}")
        sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"]).resolve(strict=True)
        jdk = Path(os.environ["JAVA_HOME"]).resolve(strict=True)
        self.home = root / "home"
        self.gradle = root / "gradle"
        self.env = {
            "HOME": str(self.home), "ANDROID_USER_HOME": str(root / "android"),
            "GRADLE_USER_HOME": str(self.gradle), "ANDROID_HOME": str(sdk),
            "JAVA_HOME": str(jdk), "PATH": f"{jdk / 'bin'}:{os.defpath}",
            "LANG": "C.UTF-8", "TZ": "UTC", "CI": "true",
            "JAVA_TOOL_OPTIONS": f"-Duser.home={self.home}",
        }
        for key in ("HOME", "ANDROID_USER_HOME", "GRADLE_USER_HOME"):
            Path(self.env[key]).mkdir()
        self.apksigner = sdk_tool(sdk, "apksigner")
        self.apksig_jar = Path(self.apksigner).parent / "lib/apksigner.jar"
        self.signer_probe = self.repo / ".github/qa/NotePayApkCertificate.java"
        if not self.apksig_jar.is_file():
            raise ValueError("Official Android apksigner.jar not installed")
        self.aapt = sdk_tool(sdk, "aapt")
        self.info = {
            "commit": self.sha,
            "jdk": subprocess.check_output([str(jdk / "bin/java"), "-version"], stderr=subprocess.STDOUT, text=True).splitlines()[0],
            "cpu_count": len(os.sched_getaffinity(0)),
            "ram_kib": int(re.search(r"^MemTotal:\s+(\d+)", Path("/proc/meminfo").read_text(), re.M)[1]),
            "gradle_properties": "\n".join(line for line in (self.repo / "gradle.properties").read_text().splitlines()
                                            if line.startswith(("org.gradle.jvmargs=", "kotlin.daemon.jvmargs="))),
            "gradle_distribution": next(line.split("=", 1)[1].rsplit("/", 1)[1] for line in
                                        (self.repo / "gradle/wrapper/gradle-wrapper.properties").read_text().splitlines()
                                        if line.startswith("distributionUrl=")),
            "runner_image": os.environ.get("ImageOS", "local") + " " + os.environ.get("ImageVersion", ""),
            "build_tools": Path(self.apksigner).parent.name,
        }

    def run(self, mode, scenario, rep, *, online=False, flavor=None):
        flavor = flavor or self.flavor
        cc, bc = MODES[mode]
        variant = f"{flavor}Debug"
        args = [
            "bash", "gradlew", "--no-daemon", "--max-workers=2", "--console=plain", "--profile", "--no-scan",
            "-Pnotepay.supabaseUrl=", "-Pnotepay.supabaseAnonKey=", "-Pnotepay.webClientId=",
            "--configuration-cache" if cc else "--no-configuration-cache",
            "--build-cache" if bc else "--no-build-cache",
            *(["--configuration-cache-problems=fail"] if cc else []),
            *([] if online else ["--offline"]),
            f":app:assemble{variant}",
        ]
        self.logs += 1
        log = self.root / f"gradle-{self.logs}.txt"
        peak = 0
        start = time.monotonic()
        with log.open("w") as handle, subprocess.Popen(
            args, cwd=self.repo, env=self.env, stdout=handle, stderr=subprocess.STDOUT,
        ) as process:
            while process.poll() is None:
                peak = max(peak, process_rss())
                try:
                    process.wait(timeout=0.2)
                except subprocess.TimeoutExpired:
                    pass
        elapsed = time.monotonic() - start
        text = log.read_text(errors="replace")
        task_results = outputs(text)
        cache_hit = "Configuration cache entry reused" in text
        stored = "Configuration cache entry stored" in text
        config = execution = None
        match = re.search(r"See the profiling report at: (file:\S+)", text)
        if match:
            path = Path(unquote(urlsplit(match[1]).path))
            if path.is_file():
                html = path.read_text()
                config = phase_seconds(html, "Configuring Projects")
                execution = phase_seconds(html, "Task Execution")

        record = {
            "mode": mode, "scenario": scenario, "rep": rep, "flavor": flavor,
            "seconds": round(elapsed, 3), "profile_configure_seconds": config,
            "profile_task_execution_seconds": execution,
            "peak_java_aapt_rss_kib": peak,
            "configuration_reused": cache_hit, "configuration_stored": stored,
            "task_counts": dict(Counter(task_results.values())),
            "ksp": task_results.get(f":app:ksp{variant}Kotlin"),
            "kotlin": task_results.get(f":app:compile{variant}Kotlin"),
            "exit": process.returncode,
        }
        self.rows.append(record)
        print(f"{flavor:4} {mode:6} #{rep} {scenario:14} {elapsed:.2f}s "
              f"config={config} config-hit={cache_hit} exit={process.returncode}", flush=True)
        if process.returncode or "BUILD SUCCESSFUL" not in text or config is None or not task_results:
            # Tail is only on CI console; never publish raw files/caches as artifacts.
            print("\n".join(text.splitlines()[-28:]), flush=True)
            raise ValueError(f"{flavor}/{mode}/{scenario}: Gradle build, profile, or task evidence failed")
        apks = list((self.repo / f"app/build/outputs/apk/{flavor.lower()}/debug").glob("*.apk"))
        if len(apks) != 1:
            raise ValueError(f"Expected one {variant} APK; got {len(apks)}")
        apk = apks[0]
        id_info = subprocess.check_output([self.aapt, "dump", "badging", str(apk)], env=self.env, text=True)
        expected_id = "com.notepay.full.debug" if flavor == "Full" else "com.notepay.debug"
        if not re.search(rf"^package: name='{re.escape(expected_id)}' ", id_info, re.M):
            raise ValueError(f"APK has the wrong application ID for {variant}")
        # Build-tools 37 renamed CLI certificate labels (for example, V3.0 Signer).
        # Use the very same official SDK verifier API and require one cryptographically verified signer.
        signature = subprocess.check_output(
            ["java", "--class-path", str(self.apksig_jar), str(self.signer_probe), str(apk)],
            env=self.env, text=True,
        ).strip()
        if re.fullmatch(r"[a-f0-9]{64}", signature) is None:
            raise ValueError(f"{variant} APK has no verifiable debug certificate")
        record["apk_payload_sha256"] = payload_digest(apk)
        record["debug_cert_sha256"] = signature
        if self.cert is None:
            self.cert = record["debug_cert_sha256"]
        if scenario != "signing" and self.cert != record["debug_cert_sha256"]:
            raise ValueError(f"Debug signing certificate unexpectedly changed for {scenario}")
        if scenario == "room":
            with ZipFile(apk) as archive:
                name = "assets/" + str(self.room_schema.relative_to(self.repo / "app/schemas"))
                schema = json.loads(archive.read(name))
            fields = [field["columnName"] for entity in schema["database"]["entities"]
                      if entity["tableName"] == "transactions" for field in entity["fields"]]
            if "cache_bench_marker" not in fields or record["ksp"] != "EXECUTED":
                raise ValueError("Room schema did not regenerate through KSP and reach the APK")
        elif scenario in ("clean", "warm", "no-op", "compose", "signing"):
            with ZipFile(apk) as archive:
                if any(name.endswith("/" + self.room_schema.name) and name.startswith("assets/com.notepay.data.local.NotePayDatabase/")
                       for name in archive.namelist()):
                    raise ValueError("APK contains the disposable Room fixture after reverting")
        return record

    def clean(self):
        for directory in (".gradle", ".kotlin", "build", "app/build"):
            shutil.rmtree(self.repo / directory, ignore_errors=True)
        for cache in (self.gradle / "caches").glob("build-cache-*"):
            shutil.rmtree(cache)
        shutil.copytree(self.root / "schemas", self.repo / "app/schemas", dirs_exist_ok=True)

    def compare(self, record):
        scenario = record["scenario"]
        key = ("base" if scenario in ("clean", "warm", "no-op", "signing") else scenario)
        digest = record["apk_payload_sha256"]
        if scenario == "clean" or scenario in ("compose", "room"):
            if record["mode"] == "off":
                self.reference.setdefault(key, digest)
        if self.reference.get(key) != digest:
            self.errors.append(f"{record['flavor']}/{record['mode']}/{scenario}: "
                               f"APK payload differs from uncached {key} reference")
        record["matches_uncached_payload"] = self.reference.get(key) == digest

    def prime(self):
        versions = [int(path.stem) for path in (self.repo / SCHEMAS).glob("*.json")]
        old = max(versions)
        self.room_schema = self.repo / SCHEMAS / f"{old + 1}.json"
        self.old_room_version = old
        (self.root / "schemas").mkdir()
        shutil.copytree(self.repo / "app/schemas", self.root / "schemas", dirs_exist_ok=True)
        for flavor in (self.flavor, "Play" if self.flavor == "Full" else "Full"):
            self.run("off", "prime", 0, online=True, flavor=flavor)

    def round(self, mode, rep):
        self.clean()
        clean = self.run(mode, "clean", rep)
        self.compare(clean)
        shutil.rmtree(self.repo / "app/build")
        warm = self.run(mode, "warm", rep)
        self.compare(warm)
        noop = self.run(mode, "no-op", rep)
        self.compare(noop)
        if MODES[mode][0]:
            if not (clean["configuration_stored"] and warm["configuration_reused"] and noop["configuration_reused"]):
                self.errors.append(f"{mode}/#{rep}: no verified configuration reuse")
        if MODES[mode][1]:
            if warm["task_counts"].get("FROM-CACHE", 0) == 0:
                self.errors.append(f"{mode}/#{rep}: no verified warm task output reuse")
        if not noop["task_counts"].get("UP-TO-DATE", 0) or noop["kotlin"] != "UP-TO-DATE":
            self.errors.append(f"{mode}/#{rep}: no-op unexpectedly compiled Kotlin")

        with temporary_change(self.repo / COMPOSE, ".padding(horizontal = 16.dp, vertical = 12.dp)",
                              ".padding(horizontal = 16.dp, vertical = 13.dp)"):
            compose = self.run(mode, "compose", rep)
            self.compare(compose)
            if compose["kotlin"] != "EXECUTED" or (MODES[mode][0] and not compose["configuration_reused"]):
                self.errors.append(f"{mode}/#{rep}: Compose edit did not recompile without changing task graph")
        restored = self.run(mode, "restore-compose", rep)
        if restored["apk_payload_sha256"] != self.reference.get("base"):
            self.errors.append(f"{mode}/#{rep}: reverting Compose did not restore the original APK")

        last = '    @ColumnInfo(name = "deleted_at_epoch_ms") val deletedAtEpochMs: Long? = null,'
        marker = '\n    @ColumnInfo(name = "cache_bench_marker", defaultValue = "0") val cacheBenchMarker: Long = 0L,'
        v = self.old_room_version
        try:
            with temporary_change(self.repo / ENTITY, last, last + marker), temporary_change(
                    self.repo / DATABASE, f"    version = {v},", f"    version = {v + 1},"):
                room = self.run(mode, "room", rep)
                self.compare(room)
                if MODES[mode][0] and not room["configuration_reused"]:
                    self.errors.append(f"{mode}/#{rep}: Room source edit unexpectedly invalidated configuration")
        finally:
            self.room_schema.unlink(missing_ok=True)
        if self.reference.get("compose") == self.reference.get("base") or self.reference.get("room") == self.reference.get("base"):
            self.errors.append("Uncached APK fixtures did not change payload")

    def configuration_smoke(self):
        self.clean()
        cold = self.run("config", "config-smoke-cold", 0)
        reused = self.run("config", "config-smoke-no-op", 0)
        if not cold["configuration_stored"] or not reused["configuration_reused"]:
            self.errors.append("Strict Configuration Cache smoke did not store and reuse the graph")
        if cold["apk_payload_sha256"] != self.reference.get("base") or reused["apk_payload_sha256"] != self.reference.get("base"):
            self.errors.append("Strict Configuration Cache smoke emitted an unexpected APK")

    def probe(self, mode):
        self.clean()
        before = self.run(mode, "probe", 0)
        other = "Play" if self.flavor == "Full" else "Full"
        switched = self.run(mode, "flavor-switch", 0, flavor=other)
        reverted = self.run(mode, "flavor-return", 0)
        if switched["configuration_reused"] or (MODES[mode][0] and not reverted["configuration_reused"]):
            self.errors.append(f"{mode}: unexpected configuration reuse switching {self.flavor} → {other} → {self.flavor}")
        if before["apk_payload_sha256"] != reverted["apk_payload_sha256"]:
            self.errors.append(f"{mode}: switching flavor changed the original APK")
        keystore = self.repo / "app/cache-bench-debug.p12"
        debug = '    signingConfigs {\n'
        alternate = debug + '''        getByName("debug") {
            storeFile = file("cache-bench-debug.p12")
            storeType = "PKCS12"
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
'''
        tool = str(Path(self.env["JAVA_HOME"]) / "bin/keytool")
        opts = ["-keystore", str(keystore), "-storetype", "PKCS12", "-storepass", "android", "-alias", "androiddebugkey"]
        subprocess.run([tool, "-genkeypair", *opts, "-keyalg", "RSA", "-keysize", "2048", "-validity", "7",
                        "-dname", "CN=NotePay Cache Pilot, O=Disposable Debug, C=US"],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=self.env)
        try:
            alt_cert = hashlib.sha256(subprocess.check_output([tool, "-exportcert", *opts], env=self.env)).hexdigest()
            with temporary_change(self.repo / "app/build.gradle.kts", debug, alternate):
                signed = self.run(mode, "signing", 0)
                self.compare(signed)
            if signed["debug_cert_sha256"] != alt_cert or alt_cert == self.cert or signed["configuration_reused"]:
                self.errors.append(f"{mode}: signing configuration change reused stale state or produced incorrect certificate")
            returned = self.run(mode, "signing-return", 0)
            if returned["apk_payload_sha256"] != before["apk_payload_sha256"]:
                self.errors.append(f"{mode}: reverting signing did not restore the original APK")
        finally:
            keystore.unlink(missing_ok=True)

    def execute(self, repetitions, smoke):
        self.prime()
        modes = ("off", "build") if smoke else tuple(MODES)
        unavailable = set()
        for rep in range(1, repetitions + 1):
            # Establish a cache-off reference first once, then rotate ordering to reduce time bias.
            offset = (rep - 1) % len(modes)
            for mode in modes[offset:] + modes[:offset]:
                if mode in unavailable:
                    continue
                try:
                    self.round(mode, rep)
                except (ValueError, OSError, subprocess.CalledProcessError) as exc:
                    self.errors.append(str(exc))
                    unavailable.add(mode)
        if smoke:
            try:
                self.configuration_smoke()
            except (ValueError, OSError, subprocess.CalledProcessError) as exc:
                self.errors.append(str(exc))
        for mode in (("build",) if smoke else ("build", "config", "both")):
            if mode not in unavailable:
                try:
                    self.probe(mode)
                except (ValueError, OSError, subprocess.CalledProcessError) as exc:
                    self.errors.append(str(exc))

    def report(self, output, repetitions, smoke):
        results = []
        for mode in MODES:
            for scenario in SCENARIOS:
                rows = [item for item in self.rows if item["mode"] == mode and item["scenario"] == scenario
                        and not item["exit"] and "apk_payload_sha256" in item and item["profile_configure_seconds"] is not None]
                if len(rows) != repetitions:
                    continue
                results.append({
                    "mode": mode, "scenario": scenario, "n": repetitions,
                    "wall_s": median(item["seconds"] for item in rows),
                    "configuration_s": median(item["profile_configure_seconds"] for item in rows),
                    "task_execution_s": median(item["profile_task_execution_seconds"] for item in rows),
                    "peak_rss_mib": median(item["peak_java_aapt_rss_kib"] for item in rows) / 1024,
                    "from_cache": median(item["task_counts"].get("FROM-CACHE", 0) for item in rows),
                    "config_hits": sum(item["configuration_reused"] for item in rows),
                })
        expected = (2 if smoke else 4) * len(SCENARIOS)
        if len(results) != expected:
            self.errors.append(f"Only {len(results)}/{expected} complete measurement groups")
        report = dict(self.info, flavor=self.flavor, repetitions=repetitions, smoke=smoke,
                      results=results, rows=self.rows, errors=self.errors)
        (output / "measurement.json").write_text(json.dumps(report, indent=2) + "\n")
        lines = [
            f"### NotePay {self.flavor}Debug cache pilot on `{self.sha[:12]}`",
            f"{self.info['jdk']}; {self.info['cpu_count']} logical CPUs; {self.info['ram_kib'] / (1024**2):.1f} GiB; 2 workers",
            "", "| Mode | Scenario | n | Wall s | Configuration s | Tasks s | JAVA/AAPT peak MiB | FROM-CACHE | Config hits |",
            "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
        ]
        lines.extend(f"| {r['mode']} | {r['scenario']} | {r['n']} | {r['wall_s']:.3f} | {r['configuration_s']:.3f} | "
                     f"{r['task_execution_s']:.3f} | {r['peak_rss_mib']:.1f} | {r['from_cache']:.0f} | {r['config_hits']} |" for r in results)
        lines += ["", "Smoke only (not acceptance evidence)." if smoke else "Comparisons across cache modes are within this flavor/job only."]
        if self.errors:
            lines += ["", "**Gates not met:**"] + [f"- {error}" for error in dict.fromkeys(self.errors)]
        (output / "summary.md").write_text("\n".join(lines) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkout", type=Path, default=Path.cwd(), help="git repository; only the committed HEAD is used")
    parser.add_argument("--out", required=True, type=Path, help="JSON/Markdown output directory, no APK or cache files")
    parser.add_argument("--flavor", required=True, choices=("Full", "Play"))
    parser.add_argument("--smoke", action="store_true", help="one repetition with cache off and build cache only")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="notepay-gradle-pilot-") as tmp:
        bench = Bench(args.checkout.resolve(), Path(tmp), args.flavor)
        repetitions = 1 if args.smoke else 3
        try:
            bench.execute(repetitions, args.smoke)
        except (ValueError, OSError, subprocess.CalledProcessError) as exc:
            bench.errors.append(str(exc))
        bench.report(args.out, repetitions, args.smoke)
        for error in dict.fromkeys(bench.errors):
            print(f"Pilot gate: {error}", flush=True)
        return bool(bench.errors)


if __name__ == "__main__":
    raise SystemExit(main())
