#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
"""Reject Compose, Core bindings and app imports in native hardware sources."""

import argparse
import os
import re
import sys
from pathlib import Path


IMPORT = re.compile(r"^\s*import\s+(?:static\s+)?([\w.*]+)", re.MULTILINE)
FORBIDDEN = ("androidx.compose", "org.jetbrains.compose", "uniffi")
HARDWARE = ("app.vauchi.contract", "app.vauchi.hardware")
TEST_SOURCE_SETS = {"test", "androidTest", "testFixtures"}


def under(name, prefix):
    return name == prefix or name.startswith(prefix + ".")


def walk_error(error):
    raise error


def production_sources(root):
    sources = []
    if (root / "src").is_symlink():
        raise OSError("linked production source root")
    for directory, children, files in os.walk(root / "src", onerror=walk_error):
        directory = Path(directory)
        if directory == root / "src":
            children[:] = [name for name in children if name not in TEST_SOURCE_SETS]
        if any((directory / name).is_symlink() for name in (*children, *files)):
            raise OSError("linked production source input")
        sources.extend(directory / name for name in files if Path(name).suffix in {".kt", ".java"})
    return sorted(sources)


def inspect(root):
    if not (root / "src/main").is_dir():
        print("no main Kotlin or Java sources in hardware input", file=sys.stderr)
        return 2
    sources = production_sources(root)
    if not any(source.is_relative_to(root / "src/main") for source in sources):
        print("no main Kotlin or Java sources in hardware input", file=sys.stderr)
        return 2
    violations = []
    for source in sources:
        for imported in IMPORT.findall(source.read_text(encoding="utf-8")):
            forbidden = any(under(imported, prefix) for prefix in FORBIDDEN)
            application = under(imported, "app.vauchi") and not any(under(imported, prefix) for prefix in HARDWARE)
            if forbidden or application:
                violations.append(f"{source.relative_to(root)}: forbidden hardware import {imported}")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print(f"Hardware boundary checked: {len(sources)} production source(s)")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    args = parser.parse_args()
    try:
        return inspect(args.root)
    except (OSError, UnicodeError):
        print("could not inspect complete hardware input", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
