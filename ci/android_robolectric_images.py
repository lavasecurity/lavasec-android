#!/usr/bin/env python3
"""Put the large files that Robolectric tests need where Robolectric and Gradle look for them.

Maven Central limits how often one address may download each of them, and CI runners share their
addresses. Neither Robolectric, which needs an Android image for each SDK level, nor Gradle, which
needs the native library, recovers from that HTTP 429. This script fetches the files before the
tests, with retries and a mirror, and accepts only the pinned bytes. It checks files restored from
a CI cache the same way. Lint needs only the library: pass --library-only.
"""
from __future__ import annotations

import hashlib
import http.client
import os
import shutil
import sys
import time
import urllib.request
from pathlib import Path

# Change these together. Robolectric's DefaultSdkProvider names the image for each SDK level, and
# Maven Central publishes the checksum beside the image, as <image>.jar.sha512.
ROBOLECTRIC = "4.18.1"
IMAGES = {
    28: ("9-robolectric-4913185-2-i7",
         "24687b9ea919eb20f5e27e47274f2aa711e98eb332d4769d34044a3b4952a713"
         "93831d0a3f61ba726dc8fe220673a76138c11a0716f304999e5b029146fe88eb"),
    29: ("10-robolectric-5803371-i7",
         "d8907eec0646ae1b71ec306cc61449c76c61a7a08eaca44eb4aa30937cfcf5dc"
         "af7d0938cbea76b3bd85a83646b012ff499faa11cea45e32df7aff62e791951f"),
    34: ("14-robolectric-10818077-i7",
         "7cdc0b1306e7865f1acd25a363073149654caee5b8e278c5ae37ff4724185724"
         "eff39f0b0111800b521e640bb28698d9d2e655134a801569a0f07470e7b5f455"),
    35: ("15-robolectric-14663667-2-i7",
         "e2eaa7eb7ddc939e24b3d34205cb727469e979d4228a2b16a28436f8f62605a1"
         "5991b701b202e5b3dfc36a6a9b4d19538d4f37a0b92275d9eccf380561df8145"),
    36: ("16-robolectric-13921718-2-i7",
         "320d9c079fd6ce64a61587d31aad44c76c26c9684b47f1b3287db24f0e0cbfe9"
         "2da5e92f429baf051e224af8ddcddec50adc96c8a73f8fe007c25bb5d21feafe"),
}
# The native library that this Robolectric version depends on, and its checksums by file extension.
LIBRARY = "nativeruntime-dist-compat"
LIBRARY_VERSION = "1.0.20"
LIBRARY_FILES = {
    "jar": "e2d46c24045f347ccd5d32bd1e70ca69eadfde922b0b3557e21467ff9de47b98"
           "fb66879763bcc9fecef7ab445f5e2908687ea567aeae8a44a9472d577f1249c6",
    "pom": "f411cfcebc7bbebac2597ad5c240599a2675ad8428f578fcfb338fa836aa2614"
           "11a600b5916cb983571d7bde2fa9fdc2ae9719494695c58b8d62007886556e38",
}
# Gradle asks Maven Central about a file even when it finds the same one in ~/.m2, and that request
# is refused too. So Gradle must take this one library from the files fetched here, and only there.
INIT_SCRIPT = """\
// Written by ci/android_robolectric_images.py. See docs/android-ci.md.
beforeSettings { settings ->
    settings.dependencyResolutionManagement {
        repositories {
            exclusiveContent {
                forRepository { maven { name = 'pinnedRobolectric'; url = uri('%s') } }
                filter { includeModule('org.robolectric', '%s') }
            }
        }
    }
}
"""
# Maven Central first, then Google's mirror of it. The checksums make the two equivalent.
SOURCES = (
    "https://repo1.maven.org/maven2",
    "https://maven-central.storage-download.googleapis.com/maven2",
)
WAITS = (0, 15, 45, 120)  # seconds before each round of downloads


def jar_path(version: str) -> str:
    return f"org/robolectric/android-all-instrumented/{version}/android-all-instrumented-{version}.jar"


def pinned_files(library_only: bool = False) -> dict[str, tuple[str, str]]:
    """Name each file, with its path in a Maven repository and its checksum."""
    library = f"org/robolectric/{LIBRARY}/{LIBRARY_VERSION}/{LIBRARY}-{LIBRARY_VERSION}"
    pinned = {f"{LIBRARY}.{kind}": (f"{library}.{kind}", sha512) for kind, sha512 in LIBRARY_FILES.items()}
    if not library_only:
        pinned |= {f"SDK {sdk}": (jar_path(version), sha512) for sdk, (version, sha512) in IMAGES.items()}
    return pinned


def matches(path: Path, sha512: str) -> bool:
    if not path.is_file():
        return False
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha512").hexdigest() == sha512


def download(url: str, target: Path, sha512: str) -> bool:
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_name(target.name + ".partial")
    try:
        with urllib.request.urlopen(url, timeout=30) as response, partial.open("wb") as stream:
            shutil.copyfileobj(response, stream, 1 << 20)
        if not matches(partial, sha512):
            raise ValueError("the checksum does not match")
        partial.replace(target)
    except (OSError, ValueError, http.client.HTTPException) as error:
        partial.unlink(missing_ok=True)
        print(f"Could not download {url}: {error}", flush=True)
        return False
    print(f"Downloaded {url}", flush=True)
    return True


def fetch(repository: Path, pinned: dict[str, tuple[str, str]], sources: tuple[str, ...] = SOURCES,
          waits: tuple[int, ...] = WAITS) -> list[str]:
    """Return the names of the files that are still missing."""
    missing = []
    for name, (path, sha512) in pinned.items():
        if matches(repository / path, sha512):
            print(f"{name}: already present", flush=True)
        else:
            (repository / path).unlink(missing_ok=True)  # Any file found there would be used.
            missing.append(name)
    for wait in waits:
        if not missing:
            break
        if wait:
            print(f"Trying again in {wait} seconds", flush=True)
            time.sleep(wait)
        for name in list(missing):
            path, sha512 = pinned[name]
            if any(download(f"{source}/{path}", repository / path, sha512) for source in sources):
                missing.remove(name)
    return missing


def use_fetched_library(repository: Path, gradle_home: Path) -> None:
    script = gradle_home / "init.d" / "robolectric-library.init.gradle"
    script.parent.mkdir(parents=True, exist_ok=True)
    script.write_text(INIT_SCRIPT % (repository.as_uri(), LIBRARY), encoding="utf-8")


def main(arguments: list[str]) -> int:
    if arguments not in ([], ["--library-only"]):
        print("usage: android_robolectric_images.py [--library-only]", file=sys.stderr)
        return 2
    repository = Path.home() / ".m2" / "repository"
    missing = fetch(repository, pinned_files(library_only=bool(arguments)))
    if missing:
        print(f"::error::Could not download these Robolectric files: {', '.join(missing)}. Gradle did not start.")
        return 1
    # On a developer's computer the setting would stay behind and reach every other Gradle project.
    if os.environ.get("GITHUB_ACTIONS") == "true":
        use_fetched_library(repository, Path(os.environ.get("GRADLE_USER_HOME") or Path.home() / ".gradle"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
