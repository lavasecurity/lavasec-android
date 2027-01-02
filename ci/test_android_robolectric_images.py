import contextlib
import hashlib
import io
import re
import tempfile
import threading
import tomllib
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from ci import android_robolectric_images as images

ANDROID = Path(__file__).resolve().parents[1] / "android"
GOOD = b"image bytes"
VERSION = "9-robolectric-test-i7"


class RobolectricImagePinsTest(unittest.TestCase):
    def test_version_is_the_one_that_gradle_uses(self) -> None:
        catalog = tomllib.loads((ANDROID / "gradle/libs.versions.toml").read_text(encoding="utf-8"))
        self.assertEqual(catalog["versions"]["robolectric"], images.ROBOLECTRIC,
                         "update the version, images, library and checksums in ci/android_robolectric_images.py")

    def test_sdk_levels_are_exactly_the_ones_that_tests_use(self) -> None:
        # A test that names no level runs on its module's target.
        used = {int(level) for build in ANDROID.glob("*/build.gradle.kts")
                for level in re.findall(r"\btargetSdk\s*=\s*(\d+)", build.read_text(encoding="utf-8"))}
        self.assertTrue(used)
        for path in ANDROID.glob("*/src/test*/**/*"):
            if path.suffix not in (".kt", ".java", ".properties"):
                continue
            source = path.read_text(encoding="utf-8")
            for config in re.findall(r"@Config\(([^)]*)\)", source):
                with self.subTest(path=path.name, config=config):
                    # A range would need every level in it.
                    self.assertNotRegex(config, r"\b(?:min|max)Sdk\b")
                    if re.search(r"\bsdk\b", config):
                        levels = re.search(r"\bsdk\s*=\s*\[([\d,\s]+)\]", config)
                        self.assertIsNotNone(levels, "name SDK levels as sdk = [28, 36]")
                        used.update(int(level) for level in re.findall(r"\d+", levels[1]))
            if path.name == "robolectric.properties":
                self.assertNotRegex(source, r"(?mi)^\s*(?:min|max)?sdk\s*[=:]")
        self.assertEqual(used, set(images.IMAGES))


class RobolectricImageFetchTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.repository = Path(directory.name)
        self.jar = self.repository / images.jar_path(VERSION)
        self.requests: list[str] = []
        self.responses: dict[str, list[tuple[int, bytes]]] = {}

        test = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                source = self.path.split("/")[1]
                test.requests.append(source)
                replies = test.responses[source]
                status, body = replies.pop(0) if len(replies) > 1 else replies[0]
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args: object) -> None:
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.base = f"http://127.0.0.1:{server.server_port}"

    def fetch(self, central: list[tuple[int, bytes]], mirror: list[tuple[int, bytes]]) -> list[str]:
        self.responses = {"central": central, "mirror": mirror}
        pinned = {"SDK 28": (images.jar_path(VERSION), hashlib.sha512(GOOD).hexdigest())}
        with patch.object(images.time, "sleep") as self.sleep, \
                patch.dict("os.environ", {"no_proxy": "127.0.0.1"}), contextlib.redirect_stdout(io.StringIO()):
            return images.fetch(self.repository, pinned, (f"{self.base}/central", f"{self.base}/mirror"), (0, 5, 10))

    def test_a_rate_limited_source_falls_back_to_the_mirror_without_waiting(self) -> None:
        self.assertEqual([], self.fetch([(429, b"")], [(200, GOOD)]))
        self.assertEqual(GOOD, self.jar.read_bytes())
        self.assertEqual(["central", "mirror"], self.requests)
        self.sleep.assert_not_called()

    def test_both_sources_are_tried_again_after_a_wait(self) -> None:
        self.assertEqual([], self.fetch([(429, b""), (200, GOOD)], [(503, b"")]))
        self.assertEqual(["central", "mirror", "central"], self.requests)
        self.sleep.assert_called_once_with(5)

    def test_retries_are_bounded_and_leave_no_file_behind(self) -> None:
        self.assertEqual(["SDK 28"], self.fetch([(429, b"")], [(429, b"")]))
        self.assertEqual(6, len(self.requests))
        self.assertEqual([], [path for path in self.repository.rglob("*") if path.is_file()])

    def test_bytes_that_do_not_match_the_checksum_are_never_kept(self) -> None:
        self.assertEqual(["SDK 28"], self.fetch([(200, b"other bytes")], [(200, GOOD[:-1])]))
        self.assertEqual([], [path for path in self.repository.rglob("*") if path.is_file()])

    def test_a_valid_cached_image_needs_no_network_and_a_damaged_one_is_replaced(self) -> None:
        self.jar.parent.mkdir(parents=True)
        self.jar.write_bytes(GOOD)
        self.assertEqual([], self.fetch([(500, b"")], [(500, b"")]))
        self.assertEqual([], self.requests)
        self.jar.write_bytes(b"damaged")
        self.assertEqual([], self.fetch([(200, GOOD)], [(500, b"")]))
        self.assertEqual(GOOD, self.jar.read_bytes())


class RobolectricStepTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.home = Path(directory.name)
        self.init_scripts = self.home / "gradle/init.d"

    def run_step(self, *arguments: str, missing: tuple[str, ...] = (), ci: str = "true") -> tuple[int, str]:
        environment = {"HOME": str(self.home), "GRADLE_USER_HOME": str(self.home / "gradle"), "GITHUB_ACTIONS": ci}
        with patch.object(images, "fetch", return_value=list(missing)) as self.fetch, \
                patch.dict("os.environ", environment), contextlib.redirect_stderr(io.StringIO()), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            return images.main(list(arguments)), output.getvalue()

    def test_gradle_takes_only_the_library_from_the_fetched_files(self) -> None:
        self.assertEqual((0, ""), self.run_step())
        (script,) = self.init_scripts.iterdir()
        self.assertEqual(".gradle", script.suffix)  # Gradle ignores other names.
        source = script.read_text(encoding="utf-8")
        self.assertIn(f"url = uri('{(self.home / '.m2/repository').as_uri()}')", source)
        self.assertIn("filter { includeModule('org.robolectric', 'nativeruntime-dist-compat') }", source)
        self.assertEqual(1, source.count("exclusiveContent"))
        self.assertEqual(1, source.count("includeModule"))

    def test_a_missing_file_fails_the_step(self) -> None:
        status, output = self.run_step(missing=("SDK 34",))
        self.assertEqual(1, status)
        self.assertIn("::error::", output)
        self.assertIn("SDK 34", output)
        self.assertFalse(self.init_scripts.exists())

    def test_gradle_settings_outside_ci_are_left_alone(self) -> None:
        self.assertEqual(0, self.run_step(ci="")[0])
        self.assertFalse(self.init_scripts.exists())

    def test_lint_jobs_fetch_the_library_without_the_images(self) -> None:
        self.assertEqual(0, self.run_step("--library-only")[0])
        library = self.fetch.call_args.args[1]
        self.assertEqual({"nativeruntime-dist-compat.jar", "nativeruntime-dist-compat.pom"}, set(library))
        for name, (path, sha512) in library.items():
            with self.subTest(name=name):
                version = images.LIBRARY_VERSION
                self.assertEqual(f"org/robolectric/nativeruntime-dist-compat/{version}/"
                                 f"nativeruntime-dist-compat-{version}.{name.rsplit('.', 1)[1]}", path)
                self.assertRegex(sha512, r"^[0-9a-f]{128}$")
        self.run_step()
        self.assertEqual(set(library) | {f"SDK {sdk}" for sdk in images.IMAGES}, set(self.fetch.call_args.args[1]))

    def test_an_unknown_option_fails_the_step(self) -> None:
        self.assertEqual(2, self.run_step("--library")[0])
        self.fetch.assert_not_called()


if __name__ == "__main__":
    unittest.main()
