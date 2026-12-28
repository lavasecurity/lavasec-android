# Android release artifacts

**Android release artifacts** builds a universal FOSS APK for
`com.lavasec.app.foss` and a Google Play AAB for `com.lavasec.app`.
The credential-free build feeds independent FOSS and Play signing jobs. FOSS is
the default: a stable tag publishes the signed APK, checksums and receipts to
GitHub after the FOSS approval alone. The Play upload bundle joins that release
after its own approval. Play testing and F-Droid admission are separate from
GitHub publication.

Every job uses the standard GitHub-hosted `ubuntu-24.04` runner in this public
repository. These are the [free standard public-repository runners](https://docs.github.com/en/actions/how-tos/write-workflows/choose-where-workflows-run/choose-the-runner-for-a-job).
The internal source keeps an inactive copy so future source exports preserve the
pipeline.

## Build without a release tag

1. Open **Actions → Android release artifacts → Run workflow**.
2. Select `main`, then run the workflow.
3. After the build passes, review the source/run and approve the
   `play-release-signing` deployment to allow Play signing.
4. Download `android-release-play-signed-<run>-<attempt>` from the successful run.
   Use `lavasec-play-<version>-<code>-upload-signed.aab` for Google Play.

The signed distribution contains:

- The Play upload-signed AAB, `play-signing-record.json` and
  `PLAY-SIGNED-SHA256SUMS`, covering the complete download.
- The unchanged six-file unsigned build described below. The original Play AAB
  is retained as signing evidence.

The unsigned build contains:

- `lavasec-foss-<version>-<code>-unsigned.apk`, including all four supported ABIs.
- `lavasec-play-<version>-<code>-unsigned.aab`.
- `SHA256SUMS` and `release-manifest.json`, identifying the exact public source,
  version, dependency-lock digests, workflow run and artifact hashes.
- `foss-boundary.json` and `foss-apk-boundary.json`, recording the resolved FOSS
  graph, actual packaged manifest, DEX, assets and native-library checks.

The signing record binds the original build to the signed AAB and existing upload
certificate. Every AAB payload entry must remain identical and have a valid
signature from that certificate. The original
`android-release-unsigned-<run>-<attempt>` download is available after the build,
including while signing awaits approval.

Actions downloads are retained for one day, matching repository CI storage policy.
A manual run creates no tag, GitHub Release or store upload. PRs changing the
pipeline, helpers or version/signing policy run the same unsigned build as
validation; PRs cannot enter signing or prepare a GitHub Release.

## Prepare artifacts for a stable version

1. Update `release/android-version.properties` through a reviewed PR. Both
   editions share its version name and deterministic stable version code.
2. Merge and check the source's CI evidence. Create a fresh `vX.Y.Z` tag on the
   reviewed public `main` commit, matching those properties, then push the tag.
3. The workflow tests and lints both editions, builds from source, verifies both
   release bundles, and checks the actual FOSS APK's package/version, release
   flags, 16 KB ZIP alignment and payload against the audited FOSS bundle.
4. Review the source and approve `foss-release-signing`. The publish job verifies
   the signature, compares the APK contents with the audited build, stages the
   APK and receipts as a draft, checks every remote asset digest, rechecks the
   source tag and publishes the release. It does not wait for Play.
5. When this version should also go to Google Play, approve `play-release-signing`.
   After the FOSS release is published, the signed AAB and
   `play-signing-record.json` are added to it. The AAB is the input for external
   testing. The private Play controller requires the whole workflow run to succeed.

Give each approval within one day of the build, because the build files are deleted
after that. If they expire, use **Re-run all jobs**.

To ship FOSS only, reject `play-release-signing`. The run then ends as failed, but the
FOSS release stays published. Start **Verify F-Droid rebuild** by hand with the tag,
because it starts automatically only after a fully successful run.

Existing releases are never overwritten. To retry Play after the FOSS release is
published, use **Re-run all jobs**: a published FOSS release is kept unchanged when its
source, version and signer match. If the failed attempt already added a Play file, first
delete the `.aab` file and `play-signing-record.json` from the release. A rerun cannot
keep them, because the private Play controller accepts only files signed in the latest
attempt, so the build stops in its first minute while either file is there. Never delete
them or rerun once this version was sent to Google Play. Inspect partial drafts and
compare their checksums before recovering an interrupted publication. Keep GitHub's immutable releases setting
off in the public repository, because it blocks adding the Play bundle.

## Stable FOSS signer

Before tagging, restrict `foss-release-signing` to reviewed stable tags and
require maintainer approval. Store a dedicated, backed-up PKCS12 signing
identity with alias `lava-foss` and one password for both key and store.
Set environment secrets `FOSS_KEYSTORE_BASE64` (single line) and
`FOSS_PASSWORD`, and variable `FOSS_CERT_SHA256` (lowercase SHA-256 of
the DER certificate). Before the first tag, replace the null pins in
`release/android-foss-signing.json` through a reviewed PR with the lowercase SHA-256 digests
of the DER certificate and raw PKCS12 file respectively. A tag build stops in
its first minute while the pins are null, and signing fails closed until both match. Never commit the keystore. Keep this identity separate from Play and QA.
The installable file is `lavasec-foss-<version>.apk`. Verify its signature
with `apksigner verify --print-certs` and compare it with the published
fingerprint. Preserve the signer for all updates.

## Protected Play signing

The public repository's `play-release-signing` environment restricts deployments
to `main` and `v*` tags and requires maintainer approval, with administrator bypass
disabled. The workflow independently restricts signing to manual `main` builds
or matching stable tags from reviewed main history. PRs and forks cannot sign.
The sole maintainer may approve their own run.

Three environment secrets contain the existing upload credentials:

- `ANDROID_UPLOAD_KEYSTORE_BASE64`
- `ANDROID_UPLOAD_KEYSTORE_PASSWORD`
- `ANDROID_UPLOAD_KEY_PASSWORD`

Restore these from the existing secure backup, not a new signing key. The reviewed
public policy in `release/android-play-signing.json` pins the existing alias,
keystore SHA-256 and upload certificate SHA-256. A mismatching key fails signing.
Key material is confined to a temporary owner-only directory, removed on success
or failure, and excluded from artifacts. Passwords are passed through subprocess
environment variables rather than command arguments. No Google credentials or
store upload permissions are configured for this job.

## F-Droid and store delivery

The signed FOSS APK and public tag allow independent rebuilds. Official
F-Droid inclusion requires a reviewed recipe and matching rebuild. The
Play upload bundle is available for a separately approved testing-track
upload. Production is a separate Play Console decision.
