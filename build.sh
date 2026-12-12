#!/bin/sh
# Builds out/clean-launcher.apk with nothing but a JDK and the Android SDK (no Gradle).
#   Needs: JDK 17+, Android SDK with any recent "platforms;android-3x" and "build-tools".
#   Windows: run from Git Bash. macOS/Linux: plain sh.
# Signing: a key.jks is created on first build (keep it, updates must use the same key).
# Override with KEYSTORE=... KEYSTORE_PASS=... sh build.sh
set -e
cd "$(dirname "$0")"

SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$SDK" ]; then
  for d in "$LOCALAPPDATA/Android/Sdk" "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    [ -d "$d" ] && SDK=$d && break
  done
fi
[ -d "$SDK" ] || { echo "Android SDK not found. Set ANDROID_HOME." >&2; exit 1; }

BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
PLATFORM=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)
JAR=$PLATFORM/android.jar
[ -f "$JAR" ] && [ -d "$BT" ] || { echo "Install a platform and build-tools with sdkmanager." >&2; exit 1; }

# On Windows the tools are .exe / .bat.
tool() { for e in "" .exe .bat; do [ -f "$BT/$1$e" ] && { echo "$BT/$1$e"; return; }; done; echo "$BT/$1"; }
CPSEP=":"; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) CPSEP=";" ;; esac
AAPT2=$(tool aapt2); D8=$(tool d8); ZIPALIGN=$(tool zipalign); APKSIGNER=$(tool apksigner)

rm -rf out
mkdir -p out/classes out/dex out/gen

"$AAPT2" compile --dir res -o out/res.zip
"$AAPT2" link -o out/base.apk -I "$JAR" --manifest AndroidManifest.xml \
  --min-sdk-version 24 --target-sdk-version 34 --java out/gen out/res.zip

# shellcheck disable=SC2046 # one argument per file on purpose
javac -nowarn -Xlint:-options -encoding UTF-8 -source 8 -target 8 -bootclasspath "$JAR$CPSEP$BT/core-lambda-stubs.jar" \
  -d out/classes $(find src out/gen -name '*.java')
# shellcheck disable=SC2046
"$D8" --release --min-api 24 --lib "$JAR" --output out/dex $(find out/classes -name '*.class')

# Add classes.dex to the APK (python's zipfile works the same on every OS).
cp out/base.apk out/unsigned.apk
python3 -I -c "import zipfile; z = zipfile.ZipFile('out/unsigned.apk', 'a', zipfile.ZIP_DEFLATED); z.write('out/dex/classes.dex', 'classes.dex'); z.close()" 2>/dev/null \
  || python -I -c "import zipfile; z = zipfile.ZipFile('out/unsigned.apk', 'a', zipfile.ZIP_DEFLATED); z.write('out/dex/classes.dex', 'classes.dex'); z.close()"
"$ZIPALIGN" -f 4 out/unsigned.apk out/aligned.apk

KS=${KEYSTORE:-key.jks}
PASS=${KEYSTORE_PASS:-cleanlauncher}
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass "$PASS" -keypass "$PASS" -alias clean \
  -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Clean Launcher" >/dev/null 2>&1
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$PASS" --out out/clean-launcher.apk out/aligned.apk

echo "Built out/clean-launcher.apk ($(wc -c < out/clean-launcher.apk) bytes)"
