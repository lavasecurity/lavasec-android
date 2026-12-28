"""Publish the FOSS release on its own, then add the verified Play bundle to it."""
import argparse
import json
import os
from pathlib import Path
import shutil

from ci import android_foss_signing as foss
from ci import android_play_signing as play
from ci import android_release_artifacts as build
from ci.release_notes import encode_notes

FOSS_RECORD = "foss-signing-record.json"


def foss_name(ctx):
    return f"lavasec-foss-{ctx['versionName']}.apk"


def require_stable(ctx):
    if ctx["mode"] != "tag" or not ctx["tag"] or "-rc" in ctx["tag"]:
        raise ValueError("stable release required")


def assemble(original, signed, output, ctx, certificate):
    """The FOSS release never needs a Play signature or any other Play file."""
    require_stable(ctx)
    name = foss_name(ctx)
    receipt = foss.verify(original / build.names(ctx)["foss"], signed / name,
                          ctx["tag"], certificate, ctx["sourceSha"])
    output.mkdir()
    shutil.copyfile(signed / name, output / name)
    (output / FOSS_RECORD).write_bytes(build.canonical(receipt))
    for item in (build.MANIFEST, *build.REPORTS):
        shutil.copyfile(original / item, output / item)
    (output / build.SUMS).write_text("".join(
        f"{build.digest(path)}  {path.name}\n" for path in sorted(output.iterdir())))
    return receipt


def verify_remote(directory, metadata, tag):
    expected = {p.name: "sha256:" + build.digest(p) for p in directory.iterdir()}
    assets = metadata["assets"]
    if (metadata["tag_name"] != tag or metadata["draft"] is not True or
            len(assets) != len(expected) or
            {a["name"]: a["digest"] for a in assets} != expected):
        raise ValueError("uploaded draft differs from verified release")


def published_assets(metadata, tag):
    if metadata["tag_name"] != tag or metadata["draft"] is not False or metadata["prerelease"] is not False:
        raise ValueError("a published stable release is required")
    return {a["name"]: a["digest"] for a in metadata["assets"]}


def verify_existing(record, metadata, ctx, certificate):
    """A rerun may only continue from a FOSS release of this exact source and signer."""
    require_stable(ctx)
    assets = published_assets(metadata, ctx["tag"])
    receipt = json.loads(record.read_bytes())
    expected = {"sourceSha": ctx["sourceSha"], "tag": ctx["tag"], "versionName": ctx["versionName"],
                "versionCode": ctx["versionCode"], "packageName": "com.lavasec.app.foss",
                "certificateSha256": certificate, "file": foss_name(ctx)}
    if (any(receipt.get(k) != v for k, v in expected.items()) or
            assets.get(FOSS_RECORD) != "sha256:" + build.digest(record) or
            assets.get(foss_name(ctx)) != f"sha256:{receipt.get('sha256')}"):
        raise ValueError("published FOSS release differs from this source or signer")


def assemble_play(signed, output, ctx):
    require_stable(ctx)
    output.mkdir()
    # The private Play controller reads exactly these two names from the release.
    for item in (play.signed_name(ctx), play.RECORD):
        shutil.copyfile(signed / item, output / item)


def verify_play_attached(directory, metadata, tag):
    assets = published_assets(metadata, tag)
    if any(assets.get(p.name) != "sha256:" + build.digest(p) for p in directory.iterdir()):
        raise ValueError("published Play bundle differs from verified release")


def public_notes(root, receipt, ctx):
    notes = root / "release-notes/en-US.txt"
    encode_notes(notes)
    text = notes.read_text()
    if "internal testing release" in text.lower():
        raise ValueError("replace internal test instructions with public release notes")
    return (f"{text.strip()}\n\nInstall **{receipt['file']}**. This one APK supports Android 9 and later. "
            "If an `.aab` file is listed, it is the Google Play upload bundle and cannot be installed directly.\n\n"
            f"FOSS signing certificate (SHA-256) `{receipt['certificateSha256']}`\n\n"
            f"Source `{ctx['sourceSha']}`. Check the APK against `SHA256SUMS`.\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("foss", "existing", "play", "verify-play"))
    command = parser.parse_args().command
    root = Path.cwd()
    temp = Path(os.environ["RUNNER_TEMP"])
    ctx = build.context(root, os.environ, publishing=True)
    if command == "foss":
        original = temp / "verified-release-assets"
        build.verify(original, ctx, root)
        receipt = assemble(original, temp / "foss-signed", temp / "distribution",
                           ctx, os.environ["FOSS_CERT_SHA256"])
        (temp / "release-notes.md").write_text(public_notes(root, receipt, ctx))
    elif command == "existing":
        verify_existing(temp / "existing" / FOSS_RECORD, json.loads((temp / "existing.json").read_bytes()),
                        ctx, os.environ["FOSS_CERT_SHA256"])
    elif command == "play":
        original = temp / "verified-play-assets"
        play.verify(original, ctx, root, os.environ)
        assemble_play(original, temp / "play-distribution", ctx)
    else:
        verify_play_attached(temp / "play-distribution",
                             json.loads((temp / "published.json").read_bytes()), ctx["tag"])


if __name__ == "__main__":
    main()
