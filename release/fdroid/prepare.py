"""Verify a rebuilt FOSS APK and stage fdroiddata metadata for review."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess

from ci.release_policy import release_defaults, version_code

PACKAGE = "com.lavasec.app.foss"
TEMPLATE = Path(__file__).with_name(PACKAGE + ".yml")


def validate(record, source, version, code, fingerprint):
    tag = "v" + version
    if not re.fullmatch(r"[0-9a-f]{40}", source) or not re.fullmatch(r"[0-9a-f]{64}", fingerprint):
        raise ValueError("missing source or pinned FOSS signer")
    if code != version_code("external", tag):
        raise ValueError("invalid stable version code")
    expected = dict(tag=tag, sourceSha=source, versionName=version, versionCode=code,
                    packageName=PACKAGE, file=f"lavasec-foss-{version}.apk", certificateSha256=fingerprint)
    if any(record[key] != value for key, value in expected.items()):
        raise ValueError("FOSS release identity mismatch")


def render(source, version, code, fingerprint):
    text = TEMPLATE.read_text().replace("@VERSION@", version).replace("@COMMIT@", source)
    text = text.replace("    disable: Await signed public release and matching rebuild\n", "")
    text = text.replace("    versionCode: 0", f"    versionCode: {code}")
    text = text.replace("CurrentVersionCode: 0", f"CurrentVersionCode: {code}")
    text = text.replace("Builds:\n", f"AllowedAPKSigningKeys: {fingerprint}\n\nBuilds:\n")
    text = text.replace("AutoUpdateMode: None", "AutoUpdateMode: Version")
    return text.replace("UpdateCheckMode: None", (
        r"UpdateCheckMode: Tags ^v[0-9]+\.[0-9]+\.[0-9]+$" "\n"
        r"UpdateCheckData: 'release/android-version.properties|versionCode=(\d+)|.|versionName=([\d.]+)'"
    ))


def verify(signed, rebuilt, fingerprint):
    certs = subprocess.check_output(["apksigner", "verify", "--print-certs", signed], text=True)
    if re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", certs, re.M) != [fingerprint]:
        raise ValueError("APK signer differs from the pinned FOSS identity")
    subprocess.run(["apksigcopier", "compare", "--unsigned", signed, rebuilt], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True)
    parser.add_argument("--fingerprint", required=True)
    parser.add_argument("--release", type=Path, required=True)
    parser.add_argument("--rebuilt", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    version, code = release_defaults()
    record = json.loads((args.release / "foss-signing-record.json").read_bytes())
    validate(record, args.source, version, code, args.fingerprint)
    signed = args.release / record["file"]
    if hashlib.sha256(signed.read_bytes()).hexdigest() != record["sha256"]:
        raise ValueError("published APK digest mismatch")
    verify(signed, args.rebuilt, args.fingerprint)
    args.output.mkdir()
    (args.output / TEMPLATE.name).write_text(render(args.source, version, code, args.fingerprint))


if __name__ == "__main__":
    main()
