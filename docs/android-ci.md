# Android check tiers

For FOSS APK and Play AAB downloads, see [release artifacts](android-release-artifacts.md).

Android follows the same separation as the iOS internal and public repositories.
Every ready pull request gets repository checks and the shared secret/mobile
security scans. Do not use skip-CI commit markers for documentation: required
contexts report successful scope receipts while expensive work stays off.

| Tier | Internal | Public |
| --- | --- | --- |
| Repository and security | Source contracts, scope fixtures, secret scan and mobile SAST | Same public source contracts and scanners |
| Shared UI | TypeScript, canonical provenance, notices, Jest, Metro bundle | Same |
| Core tests | Kotlin library tests and both edition app unit tests | Same |
| Native app | Both Debug editions and instrumentation compilation, with lint | Both editions' Debug/Release packaging, runtime-asset and FOSS boundary audits |
| Promotion | Contracts and a read-only exact-source export readiness check | The reviewed exported tree; no private promotion scripts |
| Qualification | Release packaging, optimized startup and API 28/36 journeys on main, manual runs or `full-build` PRs | Same device qualification; public native PRs also package Release |
| Advisory analysis | Shared mobile SAST; public-only CodeQL job stays inert | Java/Kotlin CodeQL on source pushes, weekly and manual runs |

Documentation-only changes run lightweight checks and report every required
context. Known JavaScript-only PR changes run UI validation and core tests while
native compilation reports a scope receipt. Specs, native files, dependency locks,
build configuration, CI changes and unknown paths rebuild. Missing/invalid Git
ranges, initial pushes and manual runs never become documentation-only.
Every non-documentation main push, including UI-only updates, retains Release
packaging and optimized startup qualification.
Classification uses the complete local Git diff, with rename detection disabled;
source deletion cannot hide behind a documentation destination. PR classification
uses the base revision's policy, so a PR cannot rewrite its own scheduling rules.

After change classification, Repo Checks, Lava UI, Android Unit Tests and App
compile run side by side. Only Android build waits for all of them, so a failure in
one check does not hide the results of the others.

Repo Checks runs `python3 ci/run_source_contracts.py`, which splits `ci/test_*.py`
over two processes and fails unless they run every discovered test. New test files
need no registration there. `python3 -m unittest discover -s ci` still runs the same
tests in one process.

App compile and Android build reuse two caches:

- **Engines:** the WireGuard and DoQ libraries, only when every engine source,
  lockfile, toolchain pin and build script is unchanged.
- **C++ objects:** ccache, which compares each file, flag and compiler.

Release, F-Droid and tag builds use neither cache. Android Unit Tests has its own cache
for [Robolectric's files](#large-files-for-robolectric-tests).

Draft PRs do not occupy build runners. Marking ready, changing `full-build`, or
converting back to draft refreshes checks and cancels obsolete PR work. Main
pushes have independent concurrency groups so a later docs push cannot cancel an
older source build.

Trusted internal work uses ephemeral Ubicloud Linux runners. Public and fork app
validation uses GitHub-hosted Linux; the shared organization security workflow
uses its pinned ephemeral scanner runners. Internal untrusted branches fail the
repository check and cannot execute the private app/promotion lanes.

Main requires pull requests, resolved conversations and passing checks, including
for administrators. Internal required contexts are Repo Checks, Android Unit Tests,
App compile (Debug, no release signing), Lava UI types, contracts, and Android
bundle, Contracts + Export Readiness, and both security scans. Public requires
Repo Checks, Android Unit Tests, Android build and both security scans. The public
build also requires successful UI validation before it may report success.

A docs/JS scope receipt is not fresh native or device qualification. Device and
optimized-startup evidence remain tied to the exact built source and APK. Source
publication does not claim store approval or F-Droid admission.

## Large files for Robolectric tests

Robolectric runs unit tests on Android system images, about 750 MB for the five SDK
levels in use. It also depends on `nativeruntime-dist-compat`, a 165 MB library that Gradle
needs for unit tests and for lint. Maven Central limits how often one address may download
each of these files, and CI runners share their addresses. Neither Robolectric nor Gradle
recovers from a refused download, so one used to fail the whole job.
`ci/android_robolectric_images.py` now fetches the files before Gradle starts:

- It tries Maven Central, then Google's mirror of it, in up to four rounds over about
  three minutes. If a file is still missing, the job stops before Gradle starts.
- It accepts only files that match the SHA-512 checksums in the script, whether they
  come from a download or a cache.
- On CI it also tells Gradle to take this one library from those files. Otherwise Gradle
  asks Maven Central about the library even when it already has the same file.

Jobs that only run lint pass `--library-only` and skip the images.

Android Unit Tests keeps the files in a cache. Its key changes with the script, which
names the Robolectric version, the SDK levels and the checksums. An empty cache only
means that the job downloads the files.

Release and tag builds run the same script without the cache, so their test inputs never
come from another run. F-Droid builds need none of these files.

## Dependency updates

Dependabot opens at most one pull request per ecosystem, plus one for npm security
fixes. Do not merge one in the public repository, which is generated: make the update
in the internal repository and promote it. Dependabot closes its pull request once the
public `main` has the new versions.

- **ICU stays on 77.** It decides which domain names are valid, and 78 and later accept
  names that iOS rejects. Move it only together with iOS.
- **`compileSdk` and `targetSdk` are separate.** Compose 1.13 needs `compileSdk` 37.1. The
  React Native libraries take a whole number, so they use 37.0 and builds install both.
  The app and the library tests still target 36.
- **Robolectric moves together with its images and its library.** Repo Checks fails until
  `ci/android_robolectric_images.py` names the new version. Update the images, the
  library and the checksums with it. Repo Checks also fails when a test uses an SDK level
  that the script does not list, and Gradle fails when the library version is wrong.
- **`setup-gradle` uses `cache-provider: basic`,** its open-source cache. The default
  loads a closed-source component under separate terms.

## Requesting deeper checks

Keep work in draft while iterating, then mark the PR ready to run its normal
change-based tiers. Add the `full-build` label when a PR needs Release packaging,
optimized startup and API 28/36 journeys, including for documentation or UI-only
changes. Removing the label refreshes the normal tiers and cancels the obsolete
PR run.

For a fresh qualification of main, manually run both **Android CI** and **Android
device tests** at the intended main revision. Check each run's source SHA before
using its APK or device evidence. Successful scope receipts on a later docs-only
commit do not qualify a new native artifact.
