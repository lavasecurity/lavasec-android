import unittest
from pathlib import Path
from unittest.mock import patch

from ci.release_policy import release_defaults
from release.fdroid import prepare


class FdroidTests(unittest.TestCase):
    def setUp(self):
        version, code = release_defaults()
        self.args = ("b" * 40, version, code, "a" * 64)
        self.record = dict(sourceSha="b" * 40, versionName=version, versionCode=code,
                           packageName="com.lavasec.app.foss", tag="v" + version,
                           certificateSha256="a" * 64, file=f"lavasec-foss-{version}.apk")

    def test_only_stable_matching_release_is_eligible(self):
        prepare.validate(self.record, *self.args)
        for field in self.record:
            with self.subTest(field=field), self.assertRaises(ValueError):
                prepare.validate({**self.record, field: "wrong"}, *self.args)
        with self.assertRaises(ValueError):
            prepare.validate(self.record, *self.args[:-1], "")

    def test_metadata_pins_exact_source_and_signer(self):
        source, version, code, fingerprint = self.args
        text = prepare.render(*self.args)
        self.assertIn("disable:", prepare.TEMPLATE.read_text())
        for token in ("disable:", "@VERSION@", "@COMMIT@", "scanignore:", "scandelete:"):
            self.assertNotIn(token, text)
        for token in (source, version, str(code), "AllowedAPKSigningKeys: " + fingerprint,
                      "releases/download/v%v/lavasec-foss-%v.apk", "UpdateCheckMode: Tags ^v"):
            self.assertIn(token, text)

    @patch("subprocess.run")
    @patch("subprocess.check_output")
    def test_must_verify_signature_before_comparing(self, cert, run):
        fingerprint = self.args[-1]
        cert.return_value = "Signer #1 certificate SHA-256 digest: " + fingerprint + "\n"
        prepare.verify("published", "rebuilt", fingerprint)
        run.assert_called_once_with(["apksigcopier", "compare", "--unsigned", "published", "rebuilt"], check=True)
        for value in ("", cert.return_value * 2, cert.return_value.replace(fingerprint, "c" * 64)):
            cert.return_value = value
            with self.assertRaises(ValueError):
                prepare.verify("published", "rebuilt", fingerprint)
        self.assertEqual(1, run.call_count)

    def test_workflow_is_read_only_and_checks_published_source(self):
        text = (Path(__file__).resolve().parents[1] / ".github/workflows/fdroid.yml").read_text()
        for token in ("contents: read", "persist-credentials: false", "workflow_run.event == 'push'",
                      "workflow_run.conclusion == 'success'", "refs/tags/$tag^{commit}",
                      "vars.FOSS_CERT_SHA256", "gh release download", ":app:assembleFossRelease"):
            self.assertIn(token, text)
        self.assertNotIn("secrets.", text)
        self.assertNotIn(": write", text)
        self.assertLess(text.index("release.fdroid.prepare"), text.index("actions/upload-artifact"))
