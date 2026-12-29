# Android editions, distribution and launch evidence

FOSS (`com.lavasec.app.foss`) is the default edition. Play (`com.lavasec.app`) is a
special edition that adds Google Play purchases and app verification. Both build from
shared protection/storage/presentation sources and use
`release/android-version.properties`. In Gradle, `defaultConfig` describes FOSS and the
`play` flavor opts in to every service value. Both editions use encrypted local files
without Lava login or cloud backup. Play retains paid Plus and can add a passkey
to a recovery phrase. FOSS unlocks all local capabilities without purchase.
Any FOSS Plus decoration is cosmetic and never changes admission or safety limits.
Commercial domain and filter quotas are removed. The shared compiler/artifact ceiling
of 2,000,000 rules, 45 MiB per acquired source, 64 profiles per persisted library and
64 MiB authoritative configuration record remain resource and parser safety limits.
FOSS uses the compiler ceiling independently of the Play Plus tier.

## One build for every Android version

Do not make a separate build for each Android version. `minSdk 28` and `targetSdk 36`
let one APK install on Android 9 and later, and code that needs a newer Android checks
the version at runtime. The emulator tests cover the oldest supported version (API 28)
and the target version (API 36), but only with the Play build; FOSS still needs its own
device acceptance (see [candidate qualification](android-release-ci.md)). The FOSS APK also contains all four processor types.
The Play edition ships one AAB, which Google Play splits by processor for each device.
Raising `targetSdk` is a source change for both editions, never an extra variant.

## Network and privacy contract

FOSS may resolve DNS, connect to user-selected upstreams and fetch selected filter
sources directly. It uses the bundled reviewed catalog, without dynamic Lava
catalog requests or catalog background workers. It does not initialize account,
purchase, entitlement, cloud-backup, telemetry or background attestation clients.
Support starts only through an explicit user action and consent; verification
failure must preserve local functionality and offer a deliberate human-support
alternative. No public client configuration or embedded shared secret proves app
origin. Native support upload remains closed until a matching protected service
contract is qualified. See the endpoint and edition tests for the source boundary.

Before launch, capture release traffic on fresh install, startup, VPN activation,
filter refresh, backup export/import, restart and background maintenance, including
timeouts, redirects and blocked Lava origins. Repeat on a device without Play
services. Static build/dependency checks alone do not establish this evidence.

## Source, toolchains and licenses

A reviewed public snapshot includes Kotlin/Java, Rust and vendored boringtun,
JNI/CMake, committed shared React Native sources and provenance, scripts,
Gradle wrapper/catalog, npm/Cargo locks and complete bundled notices. Ordinary
builds use public Google Maven/Maven Central, npm and crates.io. There is no build
step that fetches shared UI from the private development source. Provenance
records the original source identifier and immutable revision without requiring
access to it. Public source export retains no private Git history.

Use JDK 21, Node 22 (RN supports `^22.13.0 || ^24.3.0 || >= 26.0.0`), SDK platforms
37.0 and 37.1, build-tools 36.0.0, NDK 27.2.12479018, CMake 3.30.5, Rust 1.94.0 and
cargo-ndk 3.5.4. The Gradle distribution and rustup bootstrap are checksum pinned;
Cargo/npm dependencies use lockfiles. Runtime React Native/Hermes, native and
Gradle license compatibility must be audited for the exact resolved graph before
F-Droid submission; source availability is not an inclusion attestation.

## Channels and signing

| Channel | Deliverable | Required qualification |
| --- | --- | --- |
| Direct FOSS (every stable public tag) | Signed FOSS APK | Source tag, checksum, signer fingerprint, release notes, tested install/upgrade |
| F-Droid | FOSS source build | Accepted recipe/licenses, buildserver tooling, signing strategy and admission |
| Play internal | Signed Play AAB from a fresh RC tag | Exact source CI/device gates and protected signing/upload/readback |
| Play external | Stable reviewed public source, alpha testing | Verify the published signed AAB and SHA-256 with the private controller, starting with a dry run |
| Play production | Play-delivered installation | Explicit production rollout, Console policy/listing/VPN declarations and purchase/account/service acceptance |

This change does not publish any of these channels or alter repository visibility.
The existing organization Play account and app are reused. Inventory the existing
app-signing and upload certificate fingerprints/recovery ownership before signing;
never replace them as a setup shortcut. Build CI is credential-free. The Play controller checks remote inventory to prevent code reuse. RC tags also
produce a private QA APK with a distinct package and signing key. The manual
source promotion and public tag are independent of both private outputs.

Prefer upstream-signed reproducible F-Droid delivery using the same FOSS signing
lineage as official direct APKs, if qualified. Otherwise explicitly document the
independent signer before first publication. Same package IDs with different
signers cannot ordinarily update one another: support encrypted backup, uninstall,
reinstall and restore. Never distribute an upstream private key to F-Droid or add
another package ID silently. Separate Play and FOSS packages keep app data and
keystore state separate; installing FOSS does not cancel a Play subscription.
Both can be installed together, but Android VPN ownership prevents promising
simultaneous VPN operation.

`release/fdroid/com.lavasec.app.foss.yml` is a disabled review template. It must
remain disabled until a real reviewed public tag, F-Droid-approved Rust/Node/native
buildserver inputs, full dependency audit, build and signing evidence are supplied.
No scanner bypass is configured. Upstream-signature delivery and any Anti-Features
(including optional support/attestation/funding network behavior) require F-Droid
review. No funding URL is shipped without a verified owner-provided destination.
An optional donation never unlocks features or requests an account/token check.

## Version and release receipts

Both editions share marketing version and may share the code because their package
IDs differ. Codes use `major*100000000 + minor*1000000 + patch*10000 + ordinal`;
RC ordinals are 1–9998, stable ordinal is 9999, minor/patch are at most 99 and the
Play maximum is 2100000000. Thus `v2.2.3-rc3` is 202030003 and stable 2.2.3 is
202039999. Check every previously uploaded code before delivery. A changed update
artifact needs a new higher code; preserve published tags and artifact bytes.

The promotion manifest contains exact internal source SHA, exported tree digest,
version, file modes/sizes/hashes and dependency-lock digests. The later release
receipt must additionally record the public commit, edition/package, code, signer
fingerprint, artifact checksum, effective toolchain versions, CI/device acceptance,
service-contract revision and actual channel availability. Passing CI does not
prove physical-device behavior, deployed support/purchase correctness, store
approval or publication. F-Droid review timing is independent of other channels.
