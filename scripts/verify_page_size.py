#!/usr/bin/env python3
"""Check 16 KiB native-library alignment in unsigned Android release build inputs."""

import argparse
import hashlib
import re
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path
from zipfile import BadZipFile, ZIP_STORED, ZipFile

PAGE_SIZE = 16_384
MACHINES = {
    "arm64-v8a": ("ELF64", "AArch64"),
    "armeabi-v7a": ("ELF32", "ARM"),
    "x86": ("ELF32", "Intel 80386"),
    "x86_64": ("ELF64", "Advanced Micro Devices X86-64"),
}
NATIVE = r"lib/([^/]+)/([^/]+\.so)"
GAV = re.compile(r"[A-Za-z0-9._:+-]+")


@dataclass(frozen=True)
class Native:
    entry: str
    abi: str
    name: str
    digest: str
    stored: bool

    @property
    def identity(self):
        return self.abi, self.name, self.digest


def run(*args):
    return subprocess.run(args, check=False, capture_output=True, text=True)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def unique_zip(path, marker=None):
    archive = ZipFile(path)
    names = archive.namelist()
    if len(names) != len(set(names)) or (marker and marker not in names):
        archive.close()
        raise ValueError(f"{path.name}: missing {marker or 'required entries'} or duplicate ZIP entries")
    return archive


def source_candidates(manifest):
    """Match packaged lib by ABI/name; a matching digest identifies an exact binary."""
    result = {}
    if manifest is None:
        return result
    for line in manifest.read_text(encoding="utf-8").splitlines():
        variant, coordinate, location = line.split("\t", 2)
        if variant not in {"Full", "Play"} or not GAV.fullmatch(coordinate):
            raise ValueError("Invalid native-origin coordinate or variant")
        location = Path(location)
        if location.suffix.lower() not in {".aar", ".jar"}:
            continue
        with unique_zip(location) as source:
            for member in source.namelist():
                match = re.fullmatch(r"(?:jni|lib)/([^/]+)/([^/]+\.so)", member)
                if match:
                    abi, name = match.groups()
                    result.setdefault((variant, abi, name), set()).add(
                        (coordinate, digest(source.read(member)))
                    )
    return result


def native_entries(path, *, bundle=False):
    marker = "BundleConfig.pb" if bundle else "AndroidManifest.xml"
    pattern = (r"[^/]+/" if bundle else "") + NATIVE
    with unique_zip(path, marker) as archive:
        if not archive.getinfo(marker).file_size:
            raise ValueError(f"{path.name}: empty {marker}")
        if bundle and "base/manifest/AndroidManifest.xml" not in archive.namelist():
            raise ValueError(f"{path.name}: missing base bundle manifest")
        for member in archive.infolist():
            if not member.filename.endswith(".so"):
                continue
            match = re.fullmatch(pattern, member.filename)
            if not match:
                raise ValueError(f"{path.name}: unexpected native path {member.filename!r}")
            abi, name = match.groups()
            if abi not in MACHINES:
                raise ValueError(f"{path.name}: unsupported native ABI {abi!r}")
            binary = archive.read(member)
            yield Native(member.filename, abi, name, digest(binary), member.compress_type == ZIP_STORED), binary


class Gate:
    def __init__(self, zipalign, readelf, scratch, origins):
        self.zipalign = zipalign
        self.readelf = readelf
        self.scratch = scratch
        self.origins = origins
        self.lines = []
        self.errors = []

    def fail(self, reason):
        self.errors.append(reason)
        self.lines.append(f"FAIL {reason}")

    def check_binary(self, native, binary, label):
        path = self.scratch / "check.so"
        path.write_bytes(binary)
        result = run(self.readelf, "-W", "-h", "-l", str(path))
        lines = result.stdout.splitlines()
        headers = dict(
            (key.strip(), value.strip())
            for line in lines if ":" in line
            for key, value in [line.split(":", 1)]
        )
        elf_class, machine = MACHINES[native.abi]
        if (result.returncode or headers.get("Class") != elf_class or
                headers.get("Machine") != machine or not headers.get("Type", "").startswith("DYN")):
            self.fail(f"{label}: invalid shared ELF header for {native.abi}")
            return
        load = [columns for line in lines if (columns := line.split()) and columns[0] == "LOAD"]
        if not load:
            self.fail(f"{label}: no ELF PT_LOAD segments")
            return
        alignments = []
        for columns in load:
            try:
                offset, vaddr, align = (int(columns[index], 16) for index in (1, 2, -1))
            except (IndexError, ValueError):
                self.fail(f"{label}: malformed ELF PT_LOAD segment")
                return
            alignments.append(f"0x{align:x}")
            if elf_class == "ELF64" and (
                align < PAGE_SIZE or align & (align - 1) or (vaddr - offset) % PAGE_SIZE
            ):
                self.fail(f"{label}: ELF PT_LOAD not 16 KiB compatible (p_align=0x{align:x})")
        note = "checked 64-bit" if elf_class == "ELF64" else "32-bit inventory only"
        self.lines.append(f"  ELF PT_LOAD alignments: {', '.join(alignments)} ({note})")

    def inspect(self, artifact, label, variant, *, bundle=False, quiet_empty=False):
        entries = []
        try:
            for native, binary in native_entries(artifact, bundle=bundle):
                entries.append(native)
                candidates = self.origins.get((variant, native.abi, native.name), set())
                confirmed = sorted({gav for gav, sha in candidates if sha == native.digest})
                possible = sorted({gav for gav, _ in candidates})
                if confirmed:
                    source = "AAR/JAR digest match: " + ", ".join(confirmed)
                elif possible:
                    source = "AAR/JAR filename candidate (not proven): " + ", ".join(possible)
                else:
                    source = "origin unresolved in resolved AAR/JAR inputs"
                method = "stored" if native.stored else "compressed"
                self.lines.append(
                    f"{label}: {native.entry!r} abi={native.abi} sha256={native.digest} {method}; {source}"
                )
                self.check_binary(native, binary, f"{label}:{native.entry!r}")
        except (BadZipFile, OSError, RuntimeError, ValueError) as error:
            self.fail(f"{label}: {error}")
        if not bundle:
            result = run(self.zipalign, "-c", "-P", "16", "-v", "4", str(artifact))
            if result.returncode:
                self.fail(f"{label}: zipalign -c -P 16 -v 4 failed")
                self.lines.extend(
                    "  " + line for line in (result.stdout + result.stderr).splitlines()
                    if "BAD" in line or "Verification FAILED" in line
                )
            elif not quiet_empty or entries:
                self.lines.append(f"{label}: zipalign -c -P 16 -v 4 verified")
        if not entries and not quiet_empty and not any(error.startswith(label + ":") for error in self.errors):
            self.lines.append(f"{label}: native 16 KiB N/A: 0 .so entries after ZIP inventory")
        if not bundle and entries and not any(native.stored for native in entries):
            self.lines.append(f"{label}: native ZIP mapping N/A: all .so entries are compressed; ELF still checked")
        return entries

    def inspect_split_archive(self, artifact):
        entries = []
        count = 0
        try:
            with unique_zip(artifact, "toc.pb") as archive:
                for info in archive.infolist():
                    if not info.filename.endswith(".apk"):
                        continue
                    count += 1
                    inner = self.scratch / "split.apk"
                    inner.write_bytes(archive.read(info))
                    entries.extend(self.inspect(inner, f"Play AAB APK {info.filename!r}", "Play", quiet_empty=True))
        except (BadZipFile, OSError, RuntimeError, ValueError) as error:
            self.fail(f"Play AAB APK set: {error}")
        if not count:
            self.fail("Play AAB APK set: no generated APK entries")
        self.lines.append(f"Play AAB: checked {count} generated APK entries individually")
        if count and not entries and not any(error.startswith("Play AAB APK") for error in self.errors):
            self.lines.append("Play AAB generated APKs: native 16 KiB N/A: 0 .so entries across all splits")
        return entries

    def verify_bundle_coverage(self, bundle, splits, config):
        # Bundle contents and generated APKs must cover exactly the same native binaries.
        extra = {native.identity for native in splits} - {native.identity for native in bundle}
        missing = {native.identity for native in bundle} - {native.identity for native in splits}
        for name, differences in (("missing", missing), ("unexpected", extra)):
            for abi, library, sha in sorted(differences):
                self.fail(f"Play AAB APK set: {name} {abi}/{library} (sha256={sha})")
        modes = set(re.findall(r"\bPAGE_ALIGNMENT_[A-Z0-9_]+\b", config))
        if any(native.stored for native in splits) and modes != {"PAGE_ALIGNMENT_16K"}:
            self.fail(f"Play AAB config: uncompressed native splits require PAGE_ALIGNMENT_16K; saw {sorted(modes)}")
        self.lines.append("Play AAB config page alignment: " + (", ".join(sorted(modes)) or "not declared"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ("full-apk", "play-apk", "play-aab", "play-apks", "bundle-config", "report"):
        parser.add_argument("--" + argument, required=True, type=Path)
    parser.add_argument("--origins", type=Path)
    parser.add_argument("--zipalign", default="zipalign")
    parser.add_argument("--readelf", default="readelf")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        gate = Gate(args.zipalign, args.readelf, Path(directory), {})
        try:
            gate.origins = source_candidates(args.origins)
            for label, path, variant in (
                ("Full release APK", args.full_apk, "Full"),
                ("Play release APK", args.play_apk, "Play"),
                ("Play release AAB", args.play_aab, "Play"),
                ("Play generated APK set", args.play_apks, "Play"),
            ):
                with path.open("rb") as stream:
                    sha = hashlib.file_digest(stream, "sha256").hexdigest()
                gate.lines.append(f"{label}: artifact sha256={sha}")
                if path == args.play_apks:
                    continue
                entries = gate.inspect(path, label, variant, bundle=path == args.play_aab)
                if path == args.play_aab:
                    bundle = entries
            splits = gate.inspect_split_archive(args.play_apks)
            config = args.bundle_config.read_text(encoding="utf-8")
            if not config.strip():
                gate.fail("Play AAB config: bundletool returned empty metadata")
            gate.verify_bundle_coverage(bundle, splits, config)
        except (BadZipFile, OSError, RuntimeError, ValueError) as error:
            gate.fail(str(error))
        gate.lines.append("Scope: unsigned release artifact alignment only; no on-device compatibility claim.")
        gate.lines.append("Result: " + ("FAIL" if gate.errors else "PASS"))
        report = "\n".join(gate.lines) + "\n"
        args.report.write_text(report, encoding="utf-8")
        print(report, end="")
        return bool(gate.errors)


if __name__ == "__main__":
    raise SystemExit(main())
