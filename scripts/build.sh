#!/usr/bin/env bash
# VolKeep - reproducible, dependency-free (besides JDK + Android SDK) command-line build.
# Tested with JDK 17+/25 and Android SDK build-tools 36.0.0 / platform android-36.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

die() { echo "ERROR: $*" >&2; exit 1; }

# ---------------------------------------------------------------------------
# 1. Locate a JDK and the Android SDK (set ANDROID_HOME or ANDROID_SDK_ROOT to override).
# ---------------------------------------------------------------------------
for tool in java javac jar keytool; do
    command -v "$tool" >/dev/null 2>&1 || die "找不到 '$tool'。请安装 JDK 17 或更新版本并加入 PATH。"
done

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
    for candidate in \
        "${LOCALAPPDATA:-}/Android/Sdk" \
        "$HOME/Android/Sdk" \
        "$HOME/Library/Android/sdk" \
        "/usr/local/lib/android/sdk"; do
        if [ -d "$candidate" ]; then SDK="$candidate"; break; fi
    done
fi
[ -n "$SDK" ] && [ -d "$SDK" ] || die "找不到 Android SDK。请设置环境变量 ANDROID_HOME（或 ANDROID_SDK_ROOT）。"
echo "Android SDK : $SDK"

case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) EXE=".exe" ;;
    *) EXE="" ;;
esac

# Newest installed build-tools that contains all four tools.
# (Portable numeric version sort: works with both GNU and BSD/macOS sort.)
BT=""
for dir in $(ls -1 "$SDK/build-tools" 2>/dev/null | sort -t. -k1,1nr -k2,2nr -k3,3nr -k4,4nr); do
    d="$SDK/build-tools/$dir"
    if [ -x "$d/aapt2$EXE" ] && { [ -f "$d/d8.bat" ] || [ -x "$d/d8" ]; } \
        && { [ -f "$d/apksigner.bat" ] || [ -x "$d/apksigner" ]; } \
        && [ -x "$d/zipalign$EXE" ]; then
        BT="$d"
        break
    fi
done
[ -n "$BT" ] || die "$SDK/build-tools 下没有找到 aapt2/d8/zipalign/apksigner。请用 sdkmanager 安装 build-tools（如 'build-tools;36.0.0'）。"
echo "Build-tools : $BT"

# Newest installed platform android.jar (android-36 is what v1.1.6 was tested with).
ANDROID_JAR=""
for api in $(ls -1 "$SDK/platforms" 2>/dev/null | sed -n 's/^android-\([0-9][0-9]*\)$/\1/p' | sort -nr); do
    if [ -f "$SDK/platforms/android-$api/android.jar" ]; then
        ANDROID_JAR="$SDK/platforms/android-$api/android.jar"
        break
    fi
done
[ -n "$ANDROID_JAR" ] || die "$SDK/platforms 下没有 android.jar。请用 sdkmanager 安装 platforms（如 'platforms;android-36'）。"
echo "Platform    : $ANDROID_JAR"

if [ -f "$BT/d8.bat" ]; then D8="$BT/d8.bat"; else D8="$BT/d8"; fi
if [ -f "$BT/apksigner.bat" ]; then APKSIGNER="$BT/apksigner.bat"; else APKSIGNER="$BT/apksigner"; fi
AAPT2="$BT/aapt2$EXE"
ZIPALIGN="$BT/zipalign$EXE"

# ---------------------------------------------------------------------------
# 2. Clean previous intermediates (never touches the signing key).
# ---------------------------------------------------------------------------
mkdir -p build
rm -rf build/classes build/gen build/dex build/testclasses \
       build/res.zip build/base-unsigned.apk build/unaligned.apk build/aligned.apk
rm -f build/VolKeep.apk build/VolKeep.apk.idsig build/VolKeep-*.apk build/javac.log build/d8.log build/test.log
mkdir -p build/classes build/gen build/dex build/testclasses

# ---------------------------------------------------------------------------
# 3. Optional host-side unit tests for the pure-Java timer estimator.
# ---------------------------------------------------------------------------
if [ "${VOLKEEP_SKIP_TESTS:-0}" != "1" ]; then
    echo "[1/6] Running pure-JVM unit tests..."
    javac -encoding UTF-8 -d build/testclasses \
        src/indi/somebottle/volkeep/TimerEstimator.java \
        test/indi/somebottle/volkeep/TimerEstimatorTest.java
    java -Dfile.encoding=UTF-8 -cp build/testclasses indi.somebottle.volkeep.TimerEstimatorTest > build/test.log
    tail -n 1 build/test.log
fi

# ---------------------------------------------------------------------------
# 4. Compile resources + Java sources.
# ---------------------------------------------------------------------------
echo "[2/6] Compiling resources with aapt2..."
"$AAPT2" compile --dir res -o build/res.zip

echo "[3/6] Linking resources + generating R.java..."
"$AAPT2" link -o build/base-unsigned.apk -I "$ANDROID_JAR" \
    --manifest AndroidManifest.xml --java build/gen \
    --min-sdk-version 26 --target-sdk-version 31 build/res.zip
find src build/gen -name '*.java' | sort > build/sources.txt

echo "[4/6] Compiling Java sources..."
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
    -bootclasspath "$ANDROID_JAR" -d build/classes @build/sources.txt 2> build/javac.log
if [ -s build/javac.log ]; then cat build/javac.log; fi

echo "[5/6] Dexing with d8..."
"$D8" --lib "$ANDROID_JAR" --min-api 26 --output build/dex $(find build/classes -name '*.class' | sort) > build/d8.log 2>&1

# ---------------------------------------------------------------------------
# 5. Package, align, sign and verify.
# ---------------------------------------------------------------------------
echo "[6/6] Packaging, aligning and signing..."
cp build/base-unsigned.apk build/unaligned.apk
# `jar` is part of the JDK; it appends classes.dex to the APK zip.
jar --update --file build/unaligned.apk -C build/dex classes.dex >/dev/null
"$ZIPALIGN" -f -p 4 build/unaligned.apk build/aligned.apk

# Signing: reuse an existing key or create a local debug key on first build.
# Override with env vars for your own release key:
#   VOLKEEP_KEYSTORE, VOLKEEP_STORE_PASS, VOLKEEP_KEY_ALIAS
KEYSTORE="${VOLKEEP_KEYSTORE:-build/volkeep.jks}"
STORE_PASS="${VOLKEEP_STORE_PASS:-android}"
KEY_ALIAS="${VOLKEEP_KEY_ALIAS:-volkeep}"
if [ ! -f "$KEYSTORE" ]; then
    echo "          未找到签名密钥，生成新的本地调试密钥：$KEYSTORE"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass "$STORE_PASS" -keypass "$STORE_PASS" \
        -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=VolKeep Debug,O=VolKeep,C=CN" >/dev/null 2>&1
fi
"$APKSIGNER" sign --ks "$KEYSTORE" --ks-pass "pass:$STORE_PASS" --ks-key-alias "$KEY_ALIAS" \
    --key-pass "pass:$STORE_PASS" --out build/VolKeep.apk build/aligned.apk > build/sign.log 2>&1
"$APKSIGNER" verify build/VolKeep.apk >/dev/null 2>&1

VERSION="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml | head -n 1)"
VERSION="${VERSION:-unknown}"
cp build/VolKeep.apk "build/VolKeep-${VERSION}.apk"
PACKAGE="$(sed -n 's/.*package="\([^"]*\)".*/\1/p' AndroidManifest.xml | head -n 1)"
APK_SIZE="$(du -h build/VolKeep.apk | cut -f1)"
echo
echo "BUILD OK"
echo "  package : $PACKAGE"
echo "  version : $VERSION"
echo "  apk     : $ROOT/build/VolKeep.apk ($APK_SIZE)"
echo "  also    : $ROOT/build/VolKeep-${VERSION}.apk"
echo "  install : adb install -r build/VolKeep.apk"
