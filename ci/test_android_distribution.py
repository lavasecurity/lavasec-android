import hashlib
import json
import os
import subprocess
import tempfile
import textwrap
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

    def test_tags_need_complete_reviewed_signing_pins(self):
        cert, store = "a" * 64, "b" * 64
        with patch.object(Path, "read_text", return_value=json.dumps(dict(certificateSha256=cert, storeSha256=store))):
            self.assertEqual(cert, foss.reviewed_pins("v1.0.0")["certificateSha256"])
        for pins in ((None, None), (cert, None), (None, store), (cert.upper(), store), (cert, "short")):
            with self.subTest(pins=pins), patch.object(Path, "read_text", return_value=json.dumps(
                    dict(certificateSha256=pins[0], storeSha256=pins[1]))):
                with self.assertRaisesRegex(ValueError, "no reviewed FOSS signing identity"):
                    foss.reviewed_pins("v1.0.0")

    def stable(self):
        version, code = release_defaults()
        return version, dict(mode="tag", versionName=version, versionCode=code, tag=f"v{version}", sourceSha="b" * 40)

    def test_release_inventory_and_draft_digest_readback(self):
        version, ctx = self.stable()
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            out = base / "out"
            name = f"lavasec-foss-{version}.apk"
            # No Play signature, receipt or bundle is present: FOSS must not need them.
            for item in [name, build.MANIFEST, *build.REPORTS]:
                (base / item).write_text(item)
            with patch.object(foss, "verify", return_value={"file": name}) as verify:
                dist.assemble(base, base, out, ctx, "a" * 64)
                verify.assert_called_once_with(base / build.names(ctx)["foss"], base / name,
                                               ctx["tag"], "a" * 64, ctx["sourceSha"])
            self.assertEqual([name], [p.name for p in out.glob("*.apk")])
            self.assertEqual({name, dist.FOSS_RECORD, build.MANIFEST, build.SUMS, *build.REPORTS},
                             {p.name for p in out.iterdir()})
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

    def test_rerun_continues_only_from_the_same_published_source_and_signer(self):
        version, ctx = self.stable()
        cert, name = "a" * 64, f"lavasec-foss-{version}.apk"
        receipt = dict(sourceSha=ctx["sourceSha"], tag=ctx["tag"], versionName=version, versionCode=ctx["versionCode"],
                       packageName="com.lavasec.app.foss", certificateSha256=cert, file=name, sha256="d" * 64)
        with tempfile.TemporaryDirectory() as temp:
            record = Path(temp) / dist.FOSS_RECORD
            def metadata(**change):
                return {"tag_name": ctx["tag"], "draft": False, "prerelease": False, "assets": [
                    {"name": dist.FOSS_RECORD, "digest": "sha256:" + build.digest(record)},
                    {"name": name, "digest": "sha256:" + "d" * 64}], **change}
            record.write_bytes(build.canonical(receipt))
            dist.verify_existing(record, metadata(), ctx, cert)
            for change in ({"draft": True}, {"prerelease": True}, {"tag_name": "v0.0.1"}, {"assets": []},
                           {"assets": [{"name": name, "digest": "sha256:" + "d" * 64}]}):
                with self.subTest(change=change), self.assertRaises(ValueError):
                    dist.verify_existing(record, metadata(**change), ctx, cert)
            for field in receipt:
                record.write_bytes(build.canonical({**receipt, field: "wrong"}))
                with self.subTest(field=field), self.assertRaises(ValueError):
                    dist.verify_existing(record, metadata(), ctx, cert)
            with self.assertRaises(ValueError):
                dist.verify_existing(record, metadata(), dict(ctx, mode="manual"), cert)

    def test_play_adds_only_the_two_files_its_controller_reads(self):
        version, ctx = self.stable()
        names = {f"lavasec-play-{version}-{ctx['versionCode']}-upload-signed.aab", "play-signing-record.json"}
        with tempfile.TemporaryDirectory() as temp:
            signed, out = Path(temp) / "signed", Path(temp) / "out"
            signed.mkdir()
            for item in names | {build.MANIFEST, build.SUMS, play.SUMS, *build.names(ctx).values()}:
                (signed / item).write_text(item)
            with self.assertRaises(ValueError):
                dist.assemble_play(signed, out, dict(ctx, mode="manual"))
            dist.assemble_play(signed, out, ctx)
            self.assertEqual(names, {p.name for p in out.iterdir()})
            assets = [{"name": p.name, "digest": "sha256:" + build.digest(p)} for p in out.iterdir()]
            published = {"tag_name": ctx["tag"], "draft": False, "prerelease": False,
                         "assets": [{"name": "lavasec-foss.apk", "digest": "sha256:" + "d" * 64}, *assets]}
            dist.verify_play_attached(out, published, ctx["tag"])
            for change in ({"draft": True}, {"tag_name": "v0.0.1"}, {"assets": assets[:1]},
                           {"assets": [dict(a, digest="sha256:" + "0" * 64) for a in assets]}):
                with self.subTest(change=change), self.assertRaises(ValueError):
                    dist.verify_play_attached(out, dict(published, **change), ctx["tag"])

    def test_actual_rerun_script_skips_publishing_only_for_a_verified_release(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/android-release.yml").read_text()
        script = textwrap.dedent(workflow.split("- name: Keep an already published FOSS release", 1)[1]
                                 .split("run: |\n", 1)[1].split("      - name: Create a new draft", 1)[0])
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, body in (("gh", 'case "$1 $2" in "release view") [ "$STATE" = none ] && exit 1; echo "$STATE";; esac'),
                               ("python3", 'echo "$*" >> "$RUNNER_TEMP/verified"; exit "$VERIFY"')):
                (root / name).write_text("#!/usr/bin/env bash\n" + body + "\n")
                (root / name).chmod(0o755)
            for state, verify, status, output, verified in (
                    ("none", 0, 0, "published=false", False), ("true", 0, 0, "published=false", False),
                    ("false", 0, 0, "published=true", True), ("false", 1, 1, "", True)):
                for name in ("output", "verified"):
                    (root / name).write_text("")
                run = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=10, env=dict(
                    os.environ, PATH=f"{root}{os.pathsep}{os.environ['PATH']}", RUNNER_TEMP=str(root), STATE=state,
                    VERIFY=str(verify), GITHUB_OUTPUT=str(root / "output"), GITHUB_REF_NAME="v1.0.0", GITHUB_REPOSITORY="o/r"))
                with self.subTest(state=state, verify=verify):
                    self.assertEqual(status, run.returncode, run.stderr)
                    self.assertEqual(output, (root / "output").read_text().strip())
                    self.assertEqual(verified, "ci.android_distribution existing" in (root / "verified").read_text())

    def test_actual_rerun_stops_before_the_build_when_play_files_remain(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/android-release.yml").read_text()
        name = "- name: Stop a rerun early when an earlier attempt left Play files"
        self.assertEqual(1, workflow.count(name))
        self.assertLess(workflow.index(name), workflow.index("./gradlew"))
        step = workflow.split(name, 1)[1].split("      - name: ", 1)[0]
        self.assertIn("if: ${{ github.event_name == 'push' }}", step)
        script = textwrap.dedent(step.split("run: |\n", 1)[1])
        version, ctx = self.stable()
        bundle = f"lavasec-play-{version}-{ctx['versionCode']}-upload-signed.aab"
        foss_files = [f"lavasec-foss-{version}.apk", dist.FOSS_RECORD, build.MANIFEST, build.SUMS, *build.REPORTS]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "gh").write_text('#!/usr/bin/env bash\n[ "$1 $2" = "release view" ] || exit 2\n'
                                     '[ -n "$ASSETS" ] || exit 1\necho "$ASSETS"\n')
            (root / "gh").chmod(0o755)
            for case, assets, stops in (("no release", [], False), ("FOSS only", foss_files, False),
                                        ("both", [*foss_files, bundle, play.RECORD], True),
                                        ("bundle only", [*foss_files, bundle], True),
                                        ("record only", [play.RECORD, *foss_files], True)):
                run = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=10, env=dict(
                    os.environ, PATH=f"{root}{os.pathsep}{os.environ['PATH']}", ASSETS="\n".join(assets),
                    GITHUB_REF_NAME=ctx["tag"], GITHUB_REPOSITORY="o/r"))
                with self.subTest(case=case):
                    self.assertEqual(int(stops), run.returncode, run.stderr)
                    self.assertEqual(stops, "::error::" in run.stdout and "Re-run all jobs" in run.stdout)

    def test_foss_signer_is_independent_and_publication_is_tag_only(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/android-release.yml").read_text()
        before, rest = workflow.split("\n  sign_foss:")
        signer, rest = rest.split("\n  publish_foss:")
        publish, play_jobs = rest.split("\n  sign_play:")
        self.assertNotIn("secrets.FOSS_", before + publish + play_jobs)
        # FOSS is the default release: no FOSS job waits for or reads a Play job.
        self.assertNotIn("sign_play", signer + publish)
        self.assertNotIn("android_play_signing", publish)
        self.assertLess(before.index("reviewed_pins"), before.index("./gradlew"))
        self.assertNotIn("secrets.ANDROID_UPLOAD", signer)
        self.assertIn("environment: foss-release-signing", signer)
        self.assertIn("github.event_name == 'push'", signer)
        self.assertIn("needs.build.outputs.mode == 'tag'", signer)
        self.assertLess(signer.index("unpack-build"), signer.index("secrets.FOSS_PASSWORD"))
        self.assertLess(publish.index("verify_remote(temp"), publish.index("-F draft=false"))
        self.assertNotIn("contents: write", signer)
