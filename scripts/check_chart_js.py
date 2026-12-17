#!/usr/bin/env python3
"""Syntax-check every inline JavaScript block in the Android WebView chart."""
from pathlib import Path
import re
import subprocess
import sys

html_path = Path("app/src/main/assets/chart.html")
html = html_path.read_text(encoding="utf-8")
blocks = re.findall(r"<script\\b(?![^>]*\\bsrc=)[^>]*>(.*?)</script\\s*>", html, flags=re.I | re.S)
if not blocks:
    print("No inline JavaScript blocks found", file=sys.stderr)
    sys.exit(1)
for index, source in enumerate(blocks, start=1):
    if not source.strip():
        continue
    result = subprocess.run(["node", "--check", "-"], input=source, text=True, capture_output=True)
    if result.returncode:
        print(f"Inline script block {index} failed syntax check:", file=sys.stderr)
        print(result.stderr, file=sys.stderr)
        sys.exit(result.returncode)
print(f"JavaScript syntax OK ({len(blocks)} inline script block(s)).")
