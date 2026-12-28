# F-Droid inclusion

Keep the template disabled. Before the first stable release, configure the public
repository variable `FOSS_CERT_SHA256` with the approved lowercase DER SHA-256
of the stable APK signing certificate. Compare it independently with the
protected signing environment. The verification job has no signing access.

After a successful stable release, **Verify F-Droid rebuild** checks out the exact
commit, verifies the tag, rebuilds the FOSS APK and compares it with the published
APK using apksigcopier. A maintainer can repeat the check by dispatching it with
the published tag. Dispatch it when Play signing was rejected or failed, because the
automatic check needs the whole release run to succeed. A mismatch blocks metadata generation. Investigate differences
with diffoscope and fix the source build before resubmitting.

For initial inclusion, download the verified `fdroiddata-review` artifact and
place the YAML in `metadata/` in a fork of fdroiddata. Review the license,
categories, descriptions, anti-features, scanner results and native, Gradle and
npm dependencies. Confirm the listed toolchains are available on the buildserver.
Run `fdroid rewritemeta com.lavasec.app.foss`, `fdroid lint com.lavasec.app.foss`
and `fdroid build --server com.lavasec.app.foss`. Fix any buildserver or scanner
issues before opening the inclusion merge request on GitLab. Include the stable
tag, signing fingerprint, source and reproducibility evidence. A successful
GitHub rebuild alone does not establish F-Droid buildserver compatibility.

After acceptance F-Droid controls publication and checks for stable tags.
Review later generated files as diffs, preserving prior builds and upstream edits.
No workflow pushes to fdroiddata or publishes to a third-party repository.
