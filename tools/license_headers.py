#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0
"""Adds or checks SPDX licence headers on the project's tracked source files.

Dependency-free on purpose, so CI and contributors can run it without installing
the REUSE tool. Binary files and third-party licence texts are covered by REUSE.toml.

    python3 tools/license_headers.py --check   # exit 1 if a source file has no header
    python3 tools/license_headers.py --apply   # insert missing headers in place
"""

import argparse
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

TELESET_LINES = [
    "SPDX-FileCopyrightText: 2026 The Teleset authors",
    "SPDX-License-Identifier: Apache-2.0",
]

# Files whose code is adapted from scrcpy (Apache-2.0). They keep scrcpy's copyright lines.
SCRCPY_LINES = [
    "Adapted from scrcpy (https://github.com/Genymobile/scrcpy) and modified by The Teleset authors.",
    "SPDX-FileCopyrightText: 2018 Genymobile",
    "SPDX-FileCopyrightText: 2018-2026 Romain Vimont",
]
SCRCPY_FILES = {
    "helper/src/main/kotlin/org/teleset/helper/system/Workarounds.kt",
    "helper/src/main/kotlin/org/teleset/helper/system/FakeContext.kt",
}

SLASH_EXTENSIONS = {".kt", ".kts", ".rs", ".java"}
HASH_EXTENSIONS = {".sh", ".py", ".yml", ".yaml", ".toml", ".pro", ".properties", ".gradle", ".env"}
XML_EXTENSIONS = {".xml"}
MARKDOWN_EXTENSIONS = {".md"}
# Generated or vendored files that carry their own licence text (see REUSE.toml).
SKIP_NAMES = {"gradlew", "gradlew.bat", "Cargo.lock", "LICENSE"}


def tracked_files() -> list[pathlib.Path]:
    out = subprocess.run(["git", "ls-files"], cwd=ROOT, capture_output=True, text=True, check=True).stdout
    return [ROOT / line for line in out.splitlines() if line]


def header_lines(rel: str) -> list[str]:
    return (SCRCPY_LINES if rel in SCRCPY_FILES else []) + TELESET_LINES


def has_header(text: str) -> bool:
    return any("SPDX-License-Identifier:" in line for line in text.splitlines()[:20])


def render(rel: str, ext: str, text: str) -> str:
    lines = header_lines(rel)
    if ext in SLASH_EXTENSIONS:
        block = "\n".join(f"// {line}" for line in lines) + "\n\n"
        return block + text
    if ext in HASH_EXTENSIONS:
        block = "\n".join(f"# {line}" for line in lines) + "\n\n"
        if text.startswith("#!"):
            shebang, _, rest = text.partition("\n")
            return shebang + "\n" + block + rest
        return block + text
    if ext in XML_EXTENSIONS or ext in MARKDOWN_EXTENSIONS:
        block = "<!--\n" + "\n".join(lines) + "\n-->\n\n"
        if text.startswith("<?xml"):
            decl, _, rest = text.partition("\n")
            return decl + "\n" + block + rest
        return block + text
    raise ValueError(f"no header style for {ext}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true", help="report files without a header")
    mode.add_argument("--apply", action="store_true", help="add missing headers")
    args = parser.parse_args()

    missing = []
    for path in tracked_files():
        if path.name in SKIP_NAMES or not path.is_file():
            continue
        ext = path.suffix
        if ext not in SLASH_EXTENSIONS | HASH_EXTENSIONS | XML_EXTENSIONS | MARKDOWN_EXTENSIONS:
            continue
        rel = path.relative_to(ROOT).as_posix()
        text = path.read_text(encoding="utf-8")
        if has_header(text):
            continue
        missing.append(rel)
        if args.apply:
            path.write_text(render(rel, ext, text), encoding="utf-8")

    if args.apply:
        print(f"added headers to {len(missing)} files")
        return 0
    for rel in missing:
        print(f"missing SPDX header: {rel}")
    print(f"{len(missing)} file(s) missing a header")
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
