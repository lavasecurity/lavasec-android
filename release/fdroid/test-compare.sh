#!/usr/bin/env bash
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
# Give apksigcopier room for its backwards ZIP directory search.
mkdir assets
head -c 131072 /dev/urandom > assets/sample.bin
for code in 1 2; do
  cat > AndroidManifest.xml <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.lavasec.app.foss" android:versionCode="$code">
    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="36"/>
    <application android:hasCode="false"/>
</manifest>
EOF
  aapt2 link -A assets -I "$ANDROID_HOME/platforms/android-36/android.jar" --manifest AndroidManifest.xml -o "raw-$code.apk"
  # aapt2 alone can emit its central directory in a different order from
  # the local entries. Package the resources before alignment, as Gradle does.
  python3 - "$code" <<'PY'
import sys, zipfile
with zipfile.ZipFile(f"raw-{sys.argv[1]}.apk") as raw, zipfile.ZipFile("packaged.apk", "w") as out:
    for name in sorted(raw.namelist()):
        out.writestr(name, raw.read(name))
PY
  zipalign -P 16 4 packaged.apk "$code.apk"
done
export TEMP_PASS
TEMP_PASS=$(openssl rand -hex 20)
keytool -genkeypair -alias test -keyalg RSA -keystore test.p12 -storepass:env TEMP_PASS -dname CN=Disposable
apksigner sign --ks test.p12 --ks-pass env:TEMP_PASS --v1-signing-enabled false --v4-signing-enabled false --out signed.apk 1.apk
apksigcopier compare --unsigned signed.apk 1.apk
if apksigcopier compare --unsigned signed.apk 2.apk; then
  echo "Changed APK unexpectedly matched" >&2
  exit 1
fi
