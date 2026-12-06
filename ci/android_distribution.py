"""Build the public release inventory from the two independently verified signatures."""
import json
import os
from pathlib import Path
import shutil

from ci import android_foss_signing as foss
from ci import android_play_signing as play
from ci import android_release_artifacts as build
from ci.release_notes import encode_notes


def assemble(original, signed, output, ctx, certificate):
    if ctx["mode"] != "tag" or not ctx["tag"] or "-rc" in ctx["tag"]:
        raise ValueError("stable release required")
    name = f"lavasec-foss-{ctx['versionName']}.apk"
    receipt = foss.verify(original / build.names(ctx)["foss"], signed / name,
                          ctx["tag"], certificate, ctx["sourceSha"])
    output.mkdir()
    shutil.copyfile(signed / name, output / name)
    (output / "foss-signing-record.json").write_bytes(build.canonical(receipt))
    for item in (play.signed_name(ctx), play.RECORD, build.MANIFEST, *build.REPORTS):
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


if __name__ == "__main__":
    root = Path.cwd()
    temp = Path(os.environ["RUNNER_TEMP"])
    context = build.context(root, os.environ, publishing=True)
    original = temp / "verified-release-assets"
    play.verify(original, context, root, os.environ)
    notes = root / "release-notes/en-US.txt"
    encode_notes(notes)
    text = notes.read_text()
    if "internal testing release" in text.lower():
        raise ValueError("replace internal test instructions with public release notes")
    receipt = assemble(original, temp / "foss-signed", temp / "distribution",
                       context, os.environ["FOSS_CERT_SHA256"])
    (temp / "release-notes.md").write_text(
        f"{text.strip()}\n\nInstall **{receipt['file']}** for the FOSS edition. "
        "The AAB is the Google Play upload bundle.\n\n"
        f"FOSS signing certificate (SHA-256) `{receipt['certificateSha256']}`\n\n"
        f"Source `{context['sourceSha']}`. Check downloads against `SHA256SUMS`.\n")
