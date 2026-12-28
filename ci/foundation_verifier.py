"""Run the foundation verifier inside the contract tests' own process.

The tests check hundreds of one-file mutations of the same source tree. A new process per
mutation analyzed every unchanged source file again, which took most of Repo Checks. Here the
verifier is loaded once, so its per-file analysis cache lasts for the whole test process.

Only the process boundary is skipped: this calls the script's own main() on the complete
fixture tree. AndroidFoundationContractTest also runs the real command for both exit statuses.
"""
import contextlib
import functools
import io
import runpy
import subprocess
from pathlib import Path
from typing import Callable

VERIFIER = Path(__file__).resolve().parents[1] / "scripts" / "verify-android-foundation"


@functools.cache
def _verifier_main() -> Callable[[list[str]], int]:
    return runpy.run_path(str(VERIFIER))["main"]


def run_foundation_verifier(root: Path) -> subprocess.CompletedProcess[str]:
    arguments = ["--root", str(root)]
    stdout, stderr = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
        status = _verifier_main()(arguments)
    return subprocess.CompletedProcess(
        [str(VERIFIER), *arguments], status, stdout.getvalue(), stderr.getvalue()
    )
