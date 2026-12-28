import re
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

from ci import run_source_contracts as runner

ROOT = Path(__file__).resolve().parents[1]
PASSING = """
import unittest
class Example(unittest.TestCase):
    def test_passes(self): pass
"""


class SourceContractLanesTest(unittest.TestCase):
    def run_fixture(self, **modules: str) -> subprocess.CompletedProcess[str]:
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "ci"
            fixture.mkdir()
            shutil.copyfile(runner.__file__, fixture / "run_source_contracts.py")
            for name, source in modules.items():
                (fixture / f"{name}.py").write_text(textwrap.dedent(source), encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(fixture / "run_source_contracts.py")],
                capture_output=True, text=True, timeout=60,
            )

    def test_every_module_is_in_exactly_one_lane(self) -> None:
        modules = [path.stem for path in (ROOT / "ci").glob("test_*.py")]
        lanes = runner.plan_lanes(modules)
        self.assertEqual(sorted(modules), sorted(name for lane in lanes.values() for name in lane))
        self.assertIn("test_added_later", runner.plan_lanes([*modules, "test_added_later"])["contracts"])

    def test_verifier_lane_is_every_module_that_uses_the_shared_verifier(self) -> None:
        importing = {
            path.stem for path in (ROOT / "ci").glob("test_*.py")
            if re.search(r"(?m)^from ci\.foundation_verifier import", path.read_text(encoding="utf-8"))
        }
        # The public tree has no preview contract.
        self.assertEqual(importing, set(runner.plan_lanes([
            path.stem for path in (ROOT / "ci").glob("test_*.py")])["verifier"]))

    def test_both_lanes_pass_and_account_for_every_case(self) -> None:
        result = self.run_fixture(test_android_product_boundary=PASSING, test_other=PASSING)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("ran 2 of 2 discovered cases in 2 lanes", result.stdout)

    def test_modules_may_import_each_other_through_the_ci_package(self) -> None:
        result = self.run_fixture(helper="", test_other="from ci import helper\n" + PASSING)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_a_failure_in_either_lane_fails_the_run(self) -> None:
        failing = PASSING.replace("pass\n", "self.fail('lane failure')\n")
        for name in ("test_android_product_boundary", "test_other"):
            modules = {"test_android_product_boundary": PASSING, "test_other": PASSING, name: failing}
            with self.subTest(name=name):
                result = self.run_fixture(**modules)
                self.assertEqual(1, result.returncode, result.stdout)
                self.assertIn("lane failure", result.stdout)
                self.assertIn("::error::Failed lanes", result.stdout)

    def test_a_case_that_discovery_finds_but_no_lane_runs_fails(self) -> None:
        hidden = PASSING + "    if not __name__.startswith('ci.'):\n        def test_hidden(self): pass\n"
        result = self.run_fixture(test_other=hidden)
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn("ran 1 of 2 discovered cases", result.stdout)

    def test_import_errors_and_an_empty_suite_fail(self) -> None:
        self.assertNotEqual(0, self.run_fixture(test_other="import missing_module_for_contract").returncode)
        self.assertNotEqual(0, self.run_fixture().returncode)


if __name__ == "__main__":
    unittest.main()
