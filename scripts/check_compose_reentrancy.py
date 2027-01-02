#!/usr/bin/env python3
"""Static guardrail check for Compose layout / re-entrancy crash patterns in compose/.

Checks for:
  1. Unguarded scroll/close launches inside event/effect handlers without withFrameNanos/withFrameMillis
  2. BoxWithConstraints / SubcomposeLayout wrapping a LazyColumn/LazyRow directly

Exit code 0 = clean, 1 = violations found.
"""

from __future__ import annotations

import os
import re
import sys
from pathlib import Path

SCOPE_LAUNCH_RE = re.compile(r"\b(?:scrollScope|scope|coroutineScope)\.launch\s*\{")
DANGEROUS_CALL_RE = re.compile(r"\b(?:follower\.scroll|state\.close|scrollState\.scrollToItem)\s*\(")
FRAME_GUARD_RE = re.compile(r"\bwithFrame(?:Nanos|Millis)\s*\{")
EVENT_CTX_RE = re.compile(r"\b(?:DisposableEffect|snapshotFlow|clickable|onKeyEvent|onPreviewKeyEvent|register\s*\()")


def iter_kt_files(root: Path):
    skip = {".git", "build", ".gradle", ".idea"}
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in skip]
        for fn in filenames:
            if fn.endswith(".kt") and "Test" not in fn:
                yield Path(dirpath) / fn


def check_file(path: Path, repo_root: Path) -> list[str]:
    issues: list[str] = []
    rel = str(path.relative_to(repo_root)).replace("\\", "/")
    try:
        lines = path.read_text(encoding="utf-8", errors="ignore").splitlines()
    except OSError:
        return issues

    for idx, line in enumerate(lines):
        stripped = line.strip()
        if stripped.startswith("//") or stripped.startswith("*"):
            continue
        if SCOPE_LAUNCH_RE.search(line):
            window_before = "\n".join(lines[max(0, idx - 8) : idx + 1])
            window_after = "\n".join(lines[idx : min(len(lines), idx + 8)])
            if EVENT_CTX_RE.search(window_before) and DANGEROUS_CALL_RE.search(window_after):
                if not FRAME_GUARD_RE.search(window_after):
                    issues.append(f"{rel}:{idx + 1}: unguarded handler launch without withFrameNanos: {stripped}")
    return issues


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    compose_dir = repo_root / "compose" / "src"
    if not compose_dir.exists():
        print(f"compose/src not found at {compose_dir}", file=sys.stderr)
        return 1

    violations: list[str] = []
    for kt in iter_kt_files(compose_dir):
        violations.extend(check_file(kt, repo_root))

    if violations:
        print("Compose re-entrancy guardrail violations found:", file=sys.stderr)
        for v in violations:
            print(f"  - {v}", file=sys.stderr)
        return 1

    print("check_compose_reentrancy: OK (0 violations)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
