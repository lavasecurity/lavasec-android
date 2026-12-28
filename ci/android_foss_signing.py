"""Sign and verify a FOSS APK without executing its build or any of its contents."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

from ci import android_release_artifacts as build
from ci.release_policy import derive_release, release_defaults, version_code


def coordinates(tag):
    qa = "-rc" in tag
    code = version_code("internal" if qa else "external", tag)
    version, _ = release_defaults()
    if tag.split("-")[0] != "v" + version:
        raise ValueError("tag differs from checkout version")
    return ("com.lavasec.app.foss.qa" if qa else "com.lavasec.app.foss", version, code)


def tool(name, *args, password=False):
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
    env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "HOME") if k in os.environ}
    if password:
        env["FOSS_PASSWORD"] = os.environ["FOSS_PASSWORD"]
    result = subprocess.run([tools / name, *args], env=env, capture_output=True, timeout=180)
    if result.returncode:
        raise ValueError(f"{name} rejected FOSS APK")
    return result.stdout.decode()


def payload(apk):
    with zipfile.ZipFile(apk) as archive:
        entries = archive.infolist()
        if len({e.filename for e in entries}) != len(entries):
            raise ValueError("duplicate APK entry")
        return {e.filename: hashlib.sha256(archive.read(e)).digest() for e in entries}


def check_input(apk, tag):
    package, version, code = coordinates(tag)
    build.unsigned(apk)
    badging = tool("aapt2", "dump", "badging", apk)
    expected = f"package: name='{package}' versionCode='{code}' versionName='{version}'"
    if not badging.startswith(expected) or "application-debuggable" in badging:
        raise ValueError("unexpected APK identity or debug build")
    tool("zipalign", "-c", "-P", "16", "4", apk)


def verify(apk, signed, tag, certificate, source):
    check_input(apk, tag)
    if not re.fullmatch("[0-9a-f]{40}", source):
        raise ValueError("invalid source SHA")
    play = json.loads(Path("release/android-play-signing.json").read_text())
    if not re.fullmatch("[0-9a-f]{64}", certificate) or certificate == play["certificateSha256"]:
        raise ValueError("dedicated FOSS signing certificate required")
    result = tool("apksigner", "verify", "--print-certs", signed)
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)$", result, re.M)
    if signers != [certificate]:
        raise ValueError("unexpected FOSS signing certificate")
    tool("zipalign", "-c", "-P", "16", "4", signed)
    if payload(apk) != payload(signed):
        raise ValueError("signed APK payload differs from build")
    package, version, code = coordinates(tag)
    return {"sourceSha": source, "tag": tag, "versionCode": code, "versionName": version,
            "packageName": package, "certificateSha256": certificate,
            "unsignedSha256": build.digest(apk), "sha256": build.digest(signed), "file": signed.name}


def reviewed_pins(tag):
    path = "android/foss-qa-signing.json" if "-rc" in tag else "android-foss-signing.json"
    pins = json.loads((Path("release") / path).read_text())
    if any(not re.fullmatch("[a-f0-9]{64}", pins[k] or "") for k in ("certificateSha256", "storeSha256")):
        raise ValueError(f"release/{path} has no reviewed FOSS signing identity")
    return pins


def require_identity(tag, certificate, store):
    channel = "internal" if "-rc" in tag else "external"
    if os.environ.get("GITHUB_REPOSITORY") != derive_release(channel)["repository"]:
        raise ValueError("signing channel differs from repository")
    ref = os.environ.get("GITHUB_REF", "")
    if ref.startswith("refs/tags/"):
        pins = reviewed_pins(tag)
        if (ref != "refs/tags/" + tag or pins["certificateSha256"] != certificate
                or pins["storeSha256"] != hashlib.sha256(store).hexdigest()):
            raise ValueError("FOSS signing identity differs from reviewed policy")
    elif not (ref.startswith("refs/pull/") or ref == "refs/heads/main"):
        raise ValueError("unexpected signing ref")


def sign(apk, output, tag, certificate, source):
    store = base64.b64decode(os.environ["FOSS_KEYSTORE_BASE64"], validate=True)
    require_identity(tag, certificate, store)
    check_input(apk, tag)
    output.mkdir()
    signed = output / f"lavasec-foss-{tag[1:]}.apk"
    with tempfile.TemporaryDirectory() as temp:
        key = Path(temp) / "signer.p12"
        with key.open("xb") as stream:
            key.chmod(0o600)
            stream.write(store)
        tool("apksigner", "sign", "--alignment-preserved", "true", "--ks", key, "--ks-key-alias", "lava-foss",
             "--ks-pass", "env:FOSS_PASSWORD", "--v1-signing-enabled", "false",
             "--v4-signing-enabled", "false", "--out", signed, apk, password=True)
    record = verify(apk, signed, tag, certificate, source)
    (output / "foss-signing-record.json").write_bytes(build.canonical(record))
    (output / "SHA256SUMS").write_text(f"{record['sha256']}  {signed.name}\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--source", required=True)
    args = parser.parse_args()
    sign(args.apk, args.output, args.tag, os.environ["FOSS_CERT_SHA256"], args.source)
