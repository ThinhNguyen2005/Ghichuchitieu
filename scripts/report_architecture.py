#!/usr/bin/env python3
"""Report explicit Kotlin source boundaries; this pilot never gates on findings."""

import argparse
from collections import Counter
from datetime import date
import json
from pathlib import Path, PurePosixPath
import re
import time

APP = "com.notepay."
SOURCE_SETS = ("main", "full", "play")
RULES = ("DomainUiDependency", "ComposeDaoReference", "GlobalScopeReference", "CrossFeatureReference")
IDENTIFIER = r"`[^`\n]+`|[^\W\d]\w*"
PATH = rf"(?:{IDENTIFIER})(?:\s*\.\s*(?:{IDENTIFIER}|\*))*"
DIRECTIVE = re.compile(rf"(?m)^[ \t]*(package|import)[ \t]+({PATH})(?:[ \t]+as[ \t]+({IDENTIFIER}))?")
QUALIFIED = re.compile(rf"(?<![\w.`])(?:android|androidx|com|kotlinx)(?:\s*\.\s*(?:{IDENTIFIER}))+")

UI_NAMESPACES = (
    "android", "androidx.activity", "androidx.compose", "androidx.fragment", "androidx.lifecycle",
    APP + "core.designsystem", APP + "core.navigation", APP + "feature", APP + "ui",
)
DAO_NAMESPACES = (APP + "data.local.dao", APP + "data.local.NotePayDatabase", "androidx.room.RoomDatabase")
COMPOSE = "androidx.compose.runtime.Composable"
GLOBAL_SCOPE = "kotlinx.coroutines.GlobalScope"
NON_CODE_START = re.compile(r'//|/\*|"""|["\']|`[^`\n]*`')


def end_of_block_comment(source, pos):
    depth = 1
    for match in re.compile(r"/\*|\*/").finditer(source, pos + 2):
        depth += 1 if match[0] == "/*" else -1
        if depth == 0:
            return match.end()
    return len(source)


def end_of_string(source, pos, delimiter):
    cursor = pos + len(delimiter)
    while cursor < len(source):
        if source.startswith(delimiter, cursor):
            end = cursor + len(delimiter)
            if delimiter == '"""':
                # A quote immediately before the closing triple is still literal content.
                while end < len(source) and source[end] == '"':
                    end += 1
            return end
        if delimiter != '"""' and source[cursor] == "\n":
            return cursor
        if delimiter != '"""' and source[cursor] == "\\":
            cursor += 2
        elif delimiter != "'" and source.startswith("${", cursor):
            # Skip nested strings/braces too. Template expressions are deliberately
            # outside this report; a string cannot introduce a fake import/annotation.
            cursor = end_of_template(source, cursor + 2)
        else:
            cursor += 1
    return len(source)


def skip_non_code(source, match):
    symbol = match[0]
    if symbol == "//":
        newline = source.find("\n", match.end())
        return newline if newline >= 0 else len(source)
    if symbol == "/*":
        return end_of_block_comment(source, match.start())
    if symbol.startswith("`"):
        return match.end()
    return end_of_string(source, match.start(), symbol)


def end_of_template(source, pos):
    depth = 1
    starts = re.compile(NON_CODE_START.pattern + r"|[{}]")
    while match := starts.search(source, pos):
        token = match[0]
        if token in ("{", "}"):
            depth += 1 if token == "{" else -1
            if depth == 0:
                return match.end()
            pos = match.end()
        else:
            pos = skip_non_code(source, match)
    return len(source)


def mask(source):
    """Keep code offsets and newlines, removing comments and non-code literals."""
    chunks = []
    cursor = 0
    while match := NON_CODE_START.search(source, cursor):
        end = skip_non_code(source, match)
        chunks.append(source[cursor:match.start()])
        section = source[match.start():end]
        chunks.append(section if match[0].startswith("`") else re.sub(r"[^\n]", " ", section))
        cursor = end
    return "".join(chunks) + source[cursor:]


def normalize(target):
    return ".".join(part.strip().strip("`") for part in target.split("."))


def in_namespace(target, prefixes):
    return any(target == prefix or target.startswith(prefix + ".") for prefix in prefixes)


def feature(namespace):
    prefix = APP + "feature."
    return namespace[len(prefix):].split(".", 1)[0] if namespace.startswith(prefix) else None


def findings_for(source):
    code = mask(source)
    directives = list(DIRECTIVE.finditer(code))
    package = next((normalize(m[2]) for m in directives if m[1] == "package"), "")
    imports = [(m.start(2), normalize(m[2]), m[3]) for m in directives if m[1] == "import"]
    body = DIRECTIVE.sub(lambda m: re.sub(r"[^\n]", " ", m[0]), code)
    compose_aliases = {normalize(alias or "Composable") for _, target, alias in imports if target == COMPOSE}
    if any(target == "androidx.compose.runtime.*" for _, target, _ in imports):
        compose_aliases.add("Composable")
    annotation = any(
        normalize(match[1]) in compose_aliases | {COMPOSE}
        for match in re.finditer(rf"@\s*({PATH})", body)
    )
    references = [(offset, target) for offset, target, _ in imports] + [
        (m.start(), normalize(m[0])) for m in QUALIFIED.finditer(body)
    ]
    if any(target == "kotlinx.coroutines.*" for _, target, _ in imports):
        references += [
            (m.start(), GLOBAL_SCOPE) for m in re.finditer(r"(?<![\w.`])GlobalScope\b", body)
        ]

    origin_feature = feature(package)
    for offset, target in references:
        line = code.count("\n", 0, offset) + 1
        if in_namespace(package, (APP + "domain",)) and in_namespace(target, UI_NAMESPACES):
            yield "DomainUiDependency", line, target
        if annotation and in_namespace(target, DAO_NAMESPACES):
            yield "ComposeDaoReference", line, target
        if in_namespace(target, (GLOBAL_SCOPE,)):
            yield "GlobalScopeReference", line, GLOBAL_SCOPE
        if origin_feature and (destination := feature(target)) and origin_feature != destination:
            yield "CrossFeatureReference", line, target


def read_exceptions(path, today):
    records = {}
    for entry in json.loads(path.read_text(encoding="utf-8")):
        rule, file, reason = (entry[key] for key in ("rule", "path", "reason"))
        parts = PurePosixPath(file).parts
        if (rule not in RULES or not reason.strip()
                or len(parts) < 5 or parts[:2] != ("app", "src")
                or parts[2] not in SOURCE_SETS or parts[3] not in ("java", "kotlin")
                or not file.endswith(".kt") or file != PurePosixPath(file).as_posix()
                or ".." in parts or re.search(r"[*?\[\]\\]", file)):
            raise ValueError(f"Invalid exception for {file}")
        review = date.fromisoformat(entry["review_on"])
        symbols = entry["references"]
        if not isinstance(symbols, list) or not symbols:
            raise ValueError(f"Missing exception references for {file}")
        for symbol in symbols:
            if not isinstance(symbol, str) or not re.fullmatch(rf"(?:{IDENTIFIER})(?:\.(?:{IDENTIFIER}))+", symbol) \
                    or re.search(r"[*?\[\]\\]", symbol):
                raise ValueError(f"Exception must use an exact reference: {symbol}")
            key = (rule, file, symbol)
            if key in records:
                raise ValueError(f"Duplicate architecture exception: {key}")
            records[key] = {
                "status": "review-due" if today >= review else "exception",
                "reason": reason,
                "review_on": review.isoformat(),
            }
    return records


def scan(root, exceptions):
    paths = sorted(
        path
        for source_set in SOURCE_SETS
        for language_root in ("java", "kotlin")
        for path in (root / "app" / "src" / source_set / language_root).rglob("*.kt")
        if path.is_file() and not path.is_symlink() and path.resolve().is_relative_to(root)
    )
    if not paths:
        raise ValueError("No production Kotlin files found; check the repository root.")
    results = []
    used = set()
    for path in paths:
        name = path.relative_to(root).as_posix()
        for rule, line, target in sorted(set(findings_for(path.read_text(encoding="utf-8")))):
            key = (rule, name, target)
            if key in exceptions:
                used.add(key)
            results.append({
                "rule": rule,
                "path": name,
                "line": line,
                "reference": target,
                **exceptions.get(key, {"status": "candidate"}),
            })
    return {
        "mode": "report-only",
        "source_files": len(paths),
        "source_files_by_set": {source_set: sum(path.relative_to(root).parts[2] == source_set for path in paths)
                                for source_set in SOURCE_SETS},
        "findings": sorted(results, key=lambda item: (item["path"], item["line"], item["rule"])),
        "unused_exceptions": [
            {"rule": rule, "path": path, "reference": symbol}
            for rule, path, symbol in sorted(set(exceptions) - used)
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--json-out", type=Path)
    parser.add_argument("--source-revision", help="Exact checkout SHA for an externally verified source tree")
    args = parser.parse_args()
    root = args.root.resolve()
    start = time.perf_counter()
    report = scan(root, read_exceptions(root / "config/architecture/exceptions.json", date.today()))
    report["scan_ms"] = round((time.perf_counter() - start) * 1000, 1)
    if args.source_revision:
        if not re.fullmatch(r"[0-9a-f]{40}", args.source_revision):
            parser.error("--source-revision must be a 40-character Git SHA")
        report["source_revision"] = args.source_revision
    counts = Counter((finding["rule"], finding["status"]) for finding in report["findings"])
    print(f'Architecture pilot (report-only): {report["source_files"]} Kotlin files; {report["scan_ms"]} ms')
    for rule in RULES:
        print(f"{rule}: {counts[rule, 'candidate']} candidates, {counts[rule, 'exception']} exceptions, "
              f"{counts[rule, 'review-due']} due for review.")
    for finding in report["findings"]:
        print("{path}:{line}: {rule} [{status}] {reference}".format(**finding))
    for exception in report["unused_exceptions"]:
        print("Unused exception: {rule} {path} {reference}".format(**exception))
    if args.json_out:
        args.json_out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
