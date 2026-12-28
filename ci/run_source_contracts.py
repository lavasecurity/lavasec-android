#!/usr/bin/env python3
"""Run every ci/test_*.py module in two concurrent lanes, one per Repo Checks core.

The foundation verifier tests keep one core busy; the other modules mostly wait for small
subprocesses. A new module joins the second lane by itself. The run fails unless the lanes
together run exactly the tests that unittest discovery finds, so no module can be dropped.
"""
from __future__ import annotations

import re
import subprocess
import sys
import threading
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# These share one in-process verifier cache (ci/foundation_verifier.py): keep them together.
VERIFIER_MODULES = {
    "test_android_foundation_contract",
    "test_android_preview_contract",
    "test_android_product_boundary",
}


def plan_lanes(modules: list[str]) -> dict[str, list[str]]:
    lanes = {
        "verifier": sorted(VERIFIER_MODULES.intersection(modules)),
        "contracts": sorted(set(modules) - VERIFIER_MODULES),
    }
    return {name: members for name, members in lanes.items() if members}


def discovered_cases(root: Path) -> int:
    # Modules import each other as ci.<name>; a script starts with only ci/ on the path.
    sys.path.insert(0, str(root))
    loader = unittest.TestLoader()
    suite = loader.discover(str(root / "ci"), pattern="test_*.py")
    if loader.errors:
        raise SystemExit("\n".join(loader.errors))
    return suite.countTestCases()


def run_lane(name: str, modules: list[str], root: Path, results: dict[str, tuple[int, int]]) -> None:
    process = subprocess.Popen(
        [sys.executable, "-m", "unittest", "-v", *(f"ci.{module}" for module in modules)],
        cwd=root,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        errors="replace",
    )
    ran = 0
    assert process.stdout is not None
    for line in process.stdout:
        # One write per line keeps the two lanes readable in the job log.
        sys.stdout.write(f"[{name}] {line}")
        sys.stdout.flush()
        summary = re.fullmatch(r"Ran (\d+) tests? in [\d.]+s\n?", line)
        if summary:
            ran = int(summary[1])
    results[name] = (process.wait(), ran)


def main(root: Path = ROOT) -> int:
    lanes = plan_lanes([path.stem for path in (root / "ci").glob("test_*.py")])
    expected = discovered_cases(root)
    results: dict[str, tuple[int, int]] = {}
    threads = [
        threading.Thread(target=run_lane, args=(name, modules, root, results))
        for name, modules in lanes.items()
    ]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()

    failed = [name for name in lanes if results.get(name, (1, 0))[0] != 0]
    total = sum(ran for _, ran in results.values())
    print(f"Source contracts: ran {total} of {expected} discovered cases in {len(lanes)} lanes")
    if failed:
        print(f"::error::Failed lanes: {', '.join(failed)}. Search the log for 'FAIL:' or 'ERROR:'.")
        return 1
    if total != expected or not expected:
        print("::error::The lanes did not run every discovered case.")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
