#!/usr/bin/env python3
"""Reads / bumps version.properties and prints the resulting version name.

usage: version.py keep|bump
Bump rule (single digit per field): 1.0.0 -> 1.0.1 ... 1.0.9 -> 1.1.0 ... 1.9.9 -> 2.0.0
"""
import pathlib
import re
import sys

path = pathlib.Path("version.properties")
text = path.read_text() if path.exists() else ""
m = re.search(r"^VERSION_NAME\s*=\s*(\d+)\.(\d+)\.(\d+)\s*$", text, re.M)
major, minor, patch = (int(g) for g in m.groups()) if m else (1, 0, 0)

if len(sys.argv) > 1 and sys.argv[1] == "bump":
    patch += 1
    if patch > 9:
        patch = 0
        minor += 1
    if minor > 9:
        minor = 0
        major += 1

name = f"{major}.{minor}.{patch}"
code = major * 10000 + minor * 100 + patch
path.write_text(f"VERSION_NAME={name}\nVERSION_CODE={code}\n")
print(name)
