import hashlib
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from ci import android_distribution as dist
from ci import android_foss_signing as foss
from ci import android_release_artifacts as build
from ci import android_play_signing as play
from ci.release_policy import release_defaults


class DistributionTests(unittest.TestCase):
    def test_separate_package_and_version_for_qa(self):
        version, code = release_defaults()
        self.assertEqual(("com.lavasec.app.foss", version, code), foss.coordinates("v" + version))
        self.assertEqual(("com.lavasec.app.foss.qa", version, code - 9998),
                         foss.coordinates(f"v{version}-rc1"))
        for invalid in ("v1.0.999", f"v{version}-rc0", f"v{version}-rc9999"):
            with self.assertRaises(ValueError):
                foss.coordinates(invalid)

    def test_tag_signing_requires_reviewed_key_and_correct_repository(self):
        tag = "v" + release_defaults()[0]
        cert = "a" * 64
        pins = dict(certificateSha256=cert, storeSha256=hashlib.sha256(b"key").hexdigest())
        with patch.dict(os.environ, GITHUB_REPOSITORY="lavasecurity/lavasec-android",
                        GITHUB_REF="refs/tags/" + tag):
            with patch.object(foss, "derive_release", return_value={"repository": "lavasecurity/lavasec-android"}), \
                    patch.object(Path, "read_text", return_value=json.dumps(pins)):
                foss.require_identity(tag, cert, b"key")
                for invalid in [(tag, cert, b"other"), (tag, "b" * 64, b"key"), ("v0.0.0", cert, b"key")]:
                    with self.assertRaises(ValueError):
                        foss.require_identity(*invalid)
            with self.assertRaisesRegex(ValueError, "channel"):
                foss.require_identity(tag + "-rc1", cert, b"key")

    def test_release_inventory_and_draft_digest_readback(self):
        version, code = release_defaults()
        ctx = dict(mode="tag", versionName=version, versionCode=code, tag=f"v{version}", sourceSha="b" * 40)
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            out = base / "out"
            name = f"lavasec-foss-{version}.apk"
            for item in [name, play.signed_name(ctx), play.RECORD, build.MANIFEST, *build.REPORTS]:
                (base / item).write_text(item)
            with patch.object(foss, "verify", return_value={"file": name}) as verify:
                dist.assemble(base, base, out, ctx, "a" * 64)
                verify.assert_called_once_with(base / build.names(ctx)["foss"], base / name,
                                               ctx["tag"], "a" * 64, ctx["sourceSha"])
            self.assertEqual([name], [p.name for p in out.glob("*.apk")])
            self.assertEqual([play.signed_name(ctx)], [p.name for p in out.glob("*.aab")])
            metadata = {"draft": True, "tag_name": ctx["tag"],
                        "assets": [{"name": p.name, "digest": "sha256:" + build.digest(p)}
                                   for p in out.iterdir()]}
            dist.verify_remote(out, metadata, ctx["tag"])
            for change in ({"draft": False}, {"tag_name": "v0.0.1"}, {"assets": metadata["assets"][:-1]}):
                with self.assertRaises(ValueError):
                    dist.verify_remote(out, dict(metadata, **change), ctx["tag"])
            (out / name).write_text("changed")
            with self.assertRaises(ValueError):
                dist.verify_remote(out, metadata, ctx["tag"])

    def test_foss_signer_is_independent_and_publication_is_tag_only(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/android-release.yml").read_text()
        before, rest = workflow.split("\n  sign_foss:")
        signer, publish = rest.split("\n  draft:")
        self.assertNotIn("secrets.FOSS_", before + publish)
        self.assertNotIn("secrets.ANDROID_UPLOAD", signer)
        self.assertIn("environment: foss-release-signing", signer)
        self.assertIn("github.event_name == 'push'", signer)
        self.assertIn("needs.build.outputs.mode == 'tag'", signer)
        self.assertLess(signer.index("unpack-build"), signer.index("secrets.FOSS_PASSWORD"))
        self.assertLess(publish.index("verify_remote(temp"), publish.index("-F draft=false"))
        self.assertNotIn("contents: write", signer)
