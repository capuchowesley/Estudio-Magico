#!/bin/bash
# Compila o Estúdio Mágico sem Gradle: aapt2 + javac + d8 + zipalign + apksigner.
# Uso:  export ANDROID_HOME=/caminho/do/android-sdk && ./build.sh
set -e
cd "$(dirname "$0")"

ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
for d in "$HOME/.local/toolchain/android-sdk" "$HOME/Android/Sdk" /usr/local/lib/android/sdk; do
  if [ -z "$ANDROID_HOME" ] && [ -d "$d" ]; then ANDROID_HOME="$d"; fi
done
if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/.local/toolchain/jdk17" ]; then
  JAVA_HOME="$HOME/.local/toolchain/jdk17"
fi
export ANDROID_HOME JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
ANDROID_JAR=$(ls "$ANDROID_HOME"/platforms/*/android.jar | sort -V | tail -1)
echo "Build tools: $BT"
echo "android.jar: $ANDROID_JAR"

rm -rf build
mkdir -p build/classes build/dex build/gen

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 26 \
  --target-sdk-version 35 \
  --version-code 2 \
  --version-name 1.1 \
  --java build/gen \
  build/res.zip

find src -name '*.java' > build/sources.txt
javac -source 8 -target 8 -encoding UTF-8 \
  -classpath "$ANDROID_JAR" \
  -d build/classes @build/sources.txt

"$BT/d8" --min-api 26 --lib "$ANDROID_JAR" --output build/dex \
  $(find build/classes -name '*.class')

(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

# Assinatura de release: variáveis de ambiente (CI) ou keystore.properties privado.
if [ -n "${KEYSTORE_FILE:-}" ]; then
  KS="$KEYSTORE_FILE"; KS_PASS="$KEYSTORE_PASSWORD"; KEY_PASS="$KEY_PASSWORD"; ALIAS="${KEY_ALIAS:-estudio}"
else
  PROP="$HOME/workspace/estudio-magico-private/keystore.properties"
  KS=$(grep '^storeFile=' "$PROP" | cut -d= -f2-)
  KS_PASS=$(grep '^storePassword=' "$PROP" | cut -d= -f2-)
  ALIAS=$(grep '^keyAlias=' "$PROP" | cut -d= -f2-)
  KEY_PASS=$(grep '^keyPassword=' "$PROP" | cut -d= -f2-)
fi

"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --ks-key-alias "$ALIAS" --key-pass "pass:$KEY_PASS" \
  --out estudio-magico.apk build/aligned.apk
"$BT/apksigner" verify --verbose estudio-magico.apk | head -5
"$BT/aapt" dump badging estudio-magico.apk | head -4
ls -lh estudio-magico.apk
echo "APK pronto: estudio-magico.apk"
