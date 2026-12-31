#!/usr/bin/env python3
"""Workspace syntax checker for Boxmeta Agent Linux."""
import argparse
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path("/workspace").resolve()
SKIP_DIRS = {".git", ".hg", ".svn", "__pycache__", ".venv", "venv", "node_modules",
             ".gradle", "build", "dist", ".mypy_cache", ".pytest_cache"}
EXTENSIONS = {".py", ".json", ".sh", ".bash", ".js", ".mjs", ".cjs"}


def inside_root(path):
    resolved = path.resolve(strict=True)
    return resolved == ROOT or ROOT in resolved.parents


def collect(paths):
    found = []
    for raw in paths or ["."]:
        candidate = (ROOT / raw).resolve()
        if not inside_root(candidate):
            raise ValueError(f"Path escapes /workspace: {raw}")
        if candidate.is_file():
            found.append(candidate)
        elif candidate.is_dir():
            for base, dirs, names in os.walk(candidate, followlinks=False):
                dirs[:] = [d for d in dirs if d not in SKIP_DIRS and
                           not (Path(base) / d).is_symlink()]
                for name in names:
                    path = Path(base) / name
                    if path.suffix.lower() in EXTENSIONS and not path.is_symlink():
                        found.append(path)
        else:
            raise ValueError(f"Path does not exist: {raw}")
    return sorted(set(found))


def run(command, path):
    result = subprocess.run(command + [str(path)], cwd=ROOT, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return result.returncode, result.stdout.strip()


def main():
    parser = argparse.ArgumentParser(description="Check supported source syntax under /workspace.")
    parser.add_argument("paths", nargs="*", help="workspace-relative files or directories (default: all)")
    args = parser.parse_args()
    try:
        files = collect(args.paths)
    except (OSError, ValueError) as error:
        print(f"ERROR: {error}")
        return 2
    if not files:
        print("No supported source files found (.py, .json, .sh, .bash, .js, .mjs, .cjs).")
        return 2

    errors, checked, skipped = 0, 0, 0
    for path in files:
        relative = path.relative_to(ROOT)
        suffix = path.suffix.lower()
        try:
            if suffix == ".py":
                compile(path.read_text(encoding="utf-8"), str(relative), "exec")
                checked += 1
                print(f"PASS Python syntax: {relative}")
                if shutil.which("ruff"):
                    code, output = run(["ruff", "check", "--select", "E999", "--output-format", "concise"], path)
                    if code:
                        errors += 1
                        print(f"FAIL Ruff: {relative}\n{output}")
                    else:
                        print(f"PASS Ruff: {relative}")
                continue
            if suffix == ".json":
                json.loads(path.read_text(encoding="utf-8"))
                checked += 1
                print(f"PASS JSON syntax: {relative}")
                continue
            if suffix in (".sh", ".bash"):
                code, output = run(["sh", "-n"], path)
                if code:
                    errors += 1
                    print(f"FAIL shell syntax: {relative}\n{output}")
                else:
                    checked += 1
                    print(f"PASS shell syntax: {relative}")
                if shutil.which("shellcheck"):
                    code, output = run(["shellcheck"], path)
                    if code:
                        errors += 1
                        print(f"FAIL ShellCheck: {relative}\n{output}")
                    else:
                        print(f"PASS ShellCheck: {relative}")
                continue
            if suffix in (".js", ".mjs", ".cjs"):
                if not shutil.which("node"):
                    skipped += 1
                    print(f"SKIP JavaScript (Node.js unavailable): {relative}")
                    continue
                code, output = run(["node", "--check"], path)
                if code:
                    errors += 1
                    print(f"FAIL JavaScript syntax: {relative}\n{output}")
                else:
                    checked += 1
                    print(f"PASS JavaScript syntax: {relative}")
            if suffix not in EXTENSIONS:
                skipped += 1
                print(f"SKIP unsupported language: {relative}")
        except (OSError, UnicodeError, SyntaxError, json.JSONDecodeError) as error:
            errors += 1
            print(f"FAIL {relative}: {error}")

    print(f"\nSummary: {checked} syntax checks passed; {errors} errors; {skipped} skipped.")
    return 1 if errors else (0 if checked else 2)


if __name__ == "__main__":
    sys.exit(main())
