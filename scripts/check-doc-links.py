#!/usr/bin/env python3
"""List references to files that don't exist: notes/, plans/, issues/ and
scripts/ paths anywhere in the repo's own files, and relative links in
Markdown. Exit 1 if there are any. Run it after deleting an issue or plan.
Scripts named in plans/ don't count: they may not be written yet.
"""
import os
import re
import subprocess
import sys

os.chdir(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
SKIP = ("deps/", "app/src/main/assets/licenses", "app/src/main/assets/xkb")
PATH = re.compile(r"(?<![\w/.-])((?:notes|plans|issues|scripts)/[\w./-]*\w\.(?:md|sh|py|patch|conf))\b")
LINK = re.compile(r"\]\(([^)#\s]+)(?:#[^)]*)?\)")

files = subprocess.check_output(["git", "ls-files", "-co", "--exclude-standard"], text=True).splitlines()
dead = set()
for name in files:
    if name.startswith(SKIP):
        continue
    try:
        with open(name, encoding="utf-8") as f:
            lines = f.read().split("\n")
    except (OSError, UnicodeDecodeError):
        continue
    here = os.path.dirname(name)
    for number, line in enumerate(lines, 1):
        for path in PATH.findall(line):
            if name.startswith("plans/") and path.startswith("scripts/"):
                continue
            if not os.path.exists(path) and not os.path.exists(os.path.join(here, path)):
                dead.add((name, number, path))
        for path in LINK.findall(line) if name.endswith(".md") else ():
            if "://" not in path and not path.startswith("mailto:") \
                    and not os.path.exists(os.path.join(here, path)):
                dead.add((name, number, path))

for name, number, path in sorted(dead):
    print(f"{name}:{number}: {path}")
sys.exit(1 if dead else 0)
