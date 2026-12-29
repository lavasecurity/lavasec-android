#!/usr/bin/env python3
"""Put the Android images that Robolectric tests run on where Robolectric looks for them.

Robolectric downloads a missing image during the test and does not retry, so one HTTP 429 from
Maven Central fails every test class that needs the image. This script fetches the images before
the tests, with retries and a mirror, and accepts only the pinned bytes. It checks images restored
from a CI cache the same way.
"""
from __future__ import annotations

import hashlib
import http.client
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
# Maven Central first, then Google's mirror of it. The checksums make the two equivalent.
SOURCES = (
    "https://repo1.maven.org/maven2",
    "https://maven-central.storage-download.googleapis.com/maven2",
)
WAITS = (0, 15, 45, 120)  # seconds before each round of downloads


def jar_path(version: str) -> str:
    return f"org/robolectric/android-all-instrumented/{version}/android-all-instrumented-{version}.jar"


def matches(jar: Path, sha512: str) -> bool:
    if not jar.is_file():
        return False
    with jar.open("rb") as stream:
        return hashlib.file_digest(stream, "sha512").hexdigest() == sha512


def download(url: str, jar: Path, sha512: str) -> bool:
    jar.parent.mkdir(parents=True, exist_ok=True)
    partial = jar.with_name(jar.name + ".partial")
    try:
        with urllib.request.urlopen(url, timeout=30) as response, partial.open("wb") as stream:
            shutil.copyfileobj(response, stream, 1 << 20)
        if not matches(partial, sha512):
            raise ValueError("the checksum does not match")
        partial.replace(jar)
    except (OSError, ValueError, http.client.HTTPException) as error:
        partial.unlink(missing_ok=True)
        print(f"Could not download {url}: {error}", flush=True)
        return False
    print(f"Downloaded {url}", flush=True)
    return True


def fetch(repository: Path, sources: tuple[str, ...] = SOURCES, waits: tuple[int, ...] = WAITS) -> list[int]:
    """Return the SDK levels whose image is still missing."""
    missing = []
    for sdk, (version, sha512) in IMAGES.items():
        jar = repository / jar_path(version)
        if matches(jar, sha512):
            print(f"SDK {sdk}: already present", flush=True)
        else:
            jar.unlink(missing_ok=True)  # Robolectric would use any file it finds there.
            missing.append(sdk)
    for wait in waits:
        if not missing:
            break
        if wait:
            print(f"Trying again in {wait} seconds", flush=True)
            time.sleep(wait)
        for sdk in list(missing):
            version, sha512 = IMAGES[sdk]
            jar = repository / jar_path(version)
            if any(download(f"{source}/{jar_path(version)}", jar, sha512) for source in sources):
                missing.remove(sdk)
    return missing


def main() -> int:
    missing = fetch(Path.home() / ".m2" / "repository")
    if missing:
        levels = ", ".join(map(str, missing))
        print(f"::error::Could not download the Robolectric images for SDK {levels}. No test ran.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
