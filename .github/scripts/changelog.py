#!/usr/bin/env python3
"""Generates release notes from the commits since the previous v* tag.

usage: changelog.py <version> <repo_url> <output_file>
"""
import re
import subprocess
import sys

version, repo_url, out_file = sys.argv[1], sys.argv[2].rstrip("/"), sys.argv[3]


def git(*args):
    r = subprocess.run(["git", *args], capture_output=True, text=True)
    return r.stdout.strip() if r.returncode == 0 else ""


prev = git("describe", "--tags", "--abbrev=0", "--match", "v*", "HEAD")
rev_range = f"{prev}..HEAD" if prev else "HEAD"
raw = git(
    "log", rev_range, "--no-merges",
    "--pretty=format:%h%x1f%s", "--invert-grep", "--grep=^chore: bump version",
)

SECTIONS = [
    ("feat", "Features"),
    ("fix", "Bug fixes"),
    ("perf", "Performance"),
    ("refactor", "Refactoring"),
    ("docs", "Documentation"),
    ("build", "Build"),
    ("ci", "CI"),
    ("chore", "Chores"),
    ("style", "Style"),
    ("test", "Tests"),
]
conv = re.compile(r"^(" + "|".join(k for k, _ in SECTIONS) + r")(\([^)]*\))?!?:\s*(.+)$", re.I)

groups = {k: [] for k, _ in SECTIONS}
other = []
for line in raw.splitlines():
    if not line.strip():
        continue
    sha, _, subject = line.partition("\x1f")
    m = conv.match(subject)
    if m:
        groups[m.group(1).lower()].append(f"- {m.group(3)} (`{sha}`)")
    else:
        other.append(f"- {subject} (`{sha}`)")

lines = [f"## CompareKit v{version}", ""]
if any(groups.values()):
    for key, title in SECTIONS:
        if groups[key]:
            lines += [f"### {title}", *groups[key], ""]
    if other:
        lines += ["### Other changes", *other, ""]
elif other:
    lines += ["### What's changed", *other, ""]
else:
    lines += ["No code changes since the previous release.", ""]

if prev:
    lines.append(f"**Full changelog**: {repo_url}/compare/{prev}...v{version}")
else:
    lines.append(f"**Full changelog**: {repo_url}/commits/v{version}")

with open(out_file, "w", encoding="utf-8") as f:
    f.write("\n".join(lines) + "\n")
print("\n".join(lines))
