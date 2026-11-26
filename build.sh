#!/bin/sh
# Builds unknownauto.apk with the plain SDK tools (no Gradle), like the other apps here.
#   ./build.sh           build unknownauto.apk (own key)
#   ./build.sh install   build, then adb install -r onto the phone and open it
#
# UnknownAuto is an ordinary phone app: a plain adb install is fine for it. It does
# not need the Play attribution itself — it gives that attribution to other APKs.
#
# Bundles the Shizuku API (dev.rikka.shizuku:api + :provider) so the app can drive
# the install as the shell user on-device, with no computer. Fetched to libs/ once.
set -e
cd "$(dirname "$0")"
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk}
export PATH=$JAVA_HOME/bin:$PATH
SDK=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
BT=$SDK/build-tools/35.0.0
JAR=$SDK/platforms/android-35/android.jar
APK=unknownauto.apk
VERSION_CODE=${VERSION_CODE:-7}
VERSION_NAME=${VERSION_NAME:-1.6}
MODE=${1:-build}

# --- dependencies (Shizuku API, ARSCLib, apksig) ---------------------------
# api+provider are the client; aidl+shared hold the moe.shizuku.server.* stubs they need.
SHIZUKU_VER=13.1.5
ARSCLIB_VER=1.4.0
APKSIG_VER=8.7.3
mkdir -p libs
for a in api provider aidl shared; do
    if [ ! -f "libs/shizuku-$a.jar" ]; then
        echo "fetching shizuku-$a $SHIZUKU_VER"
        curl -fsSL "https://repo1.maven.org/maven2/dev/rikka/shizuku/$a/$SHIZUKU_VER/$a-$SHIZUKU_VER.aar" -o "libs/_$a.aar"
        (cd libs && unzip -oq "_$a.aar" classes.jar && mv classes.jar "shizuku-$a.jar" && rm -f "_$a.aar")
    fi
done
if [ ! -f "libs/arsclib-$ARSCLIB_VER.jar" ]; then
    echo "fetching arsclib $ARSCLIB_VER"
    curl -fsSL "https://repo1.maven.org/maven2/io/github/reandroid/ARSCLib/$ARSCLIB_VER/ARSCLib-$ARSCLIB_VER.jar" -o "libs/arsclib-$ARSCLIB_VER.jar"
fi
if [ ! -f "libs/apksig-$APKSIG_VER.jar" ]; then
    echo "fetching apksig $APKSIG_VER"
    curl -fsSL "https://dl.google.com/dl/android/maven2/com/android/tools/build/apksig/$APKSIG_VER/apksig-$APKSIG_VER.jar" -o "libs/apksig-$APKSIG_VER.jar"
fi
LIB_JARS="libs/shizuku-api.jar libs/shizuku-aidl.jar libs/shizuku-shared.jar libs/shizuku-provider.jar libs/arsclib-$ARSCLIB_VER.jar libs/apksig-$APKSIG_VER.jar"
LIBS=$(echo $LIB_JARS | tr ' ' ':')

rm -rf build
mkdir -p build/classes build/dex build/gen build/javares

$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -o build/base.apk -I "$JAR" \
    --manifest AndroidManifest.xml \
    --java build/gen --auto-add-overlay -R build/res.zip \
    --min-sdk-version 26 --target-sdk-version 35 \
    --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

# AIDL -> generated Java (the Shizuku user-service interface)
$BT/aidl -p "$SDK/platforms/android-35/framework.aidl" -I src -o build/gen src/com/mag/unknownauto/IShellService.aidl

javac --release 17 -nowarn -Xlint:-options -encoding UTF-8 -classpath "$JAR:$LIBS" \
    -d build/classes $(find src build/gen -name '*.java')
(cd build/classes && jar cf ../classes.jar .)
$BT/d8 --release --min-api 26 --lib "$JAR" --output build/dex \
    build/classes.jar $LIB_JARS

rm -rf build/javares
mkdir -p build/javares
for j in $LIB_JARS; do
    unzip -oq "$j" -d build/javares -x '*.class' 'META-INF/*' 'META-INF/' 'LICENSE' 'module-info.class' >/dev/null 2>&1 || true
done
find build/javares -type d -empty -delete

cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes*.dex)
if [ -n "$(ls -A build/javares)" ]; then
    (cd build/javares && zip -qr ../unsigned.apk .)
fi
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk

KEYSTORE="${KEYSTORE:-keys/unknownauto.keystore}"
KS_PASS="${KS_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-unknownauto}"
KEY_PASS="${KEY_PASS:-$KS_PASS}"
if [ ! -f "$KEYSTORE" ]; then
    if [ "$KEYSTORE" = "keys/unknownauto.keystore" ]; then
        mkdir -p keys
        keytool -genkeypair -keystore "$KEYSTORE" \
            -storepass "$KS_PASS" -keypass "$KEY_PASS" -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 \
            -validity 10000 -dname "CN=UnknownAuto" >/dev/null 2>&1
    else
        echo "keystore not found: $KEYSTORE" >&2
        exit 1
    fi
fi
$BT/apksigner -J-enable-native-access=ALL-UNNAMED sign --ks "$KEYSTORE" \
    --ks-pass "pass:$KS_PASS" --ks-key-alias "$KEY_ALIAS" --key-pass "pass:$KEY_PASS" \
    --out $APK build/aligned.apk
rm -f $APK.idsig
unzip -l $APK | grep -q ' arsclib.properties$' || { echo "arsclib.properties is missing from $APK" >&2; exit 1; }
echo "built $APK"

if [ "$MODE" = "install" ]; then
    adb install -r $APK
    adb shell am start -n com.mag.unknownauto/.InstallActivity
    echo "opened UnknownAuto on the phone"
fi
