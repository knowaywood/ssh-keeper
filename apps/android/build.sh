#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out="$(cd ../.. && pwd)/target/android"
mkdir -p "$out"
sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
export PATH="${BUILD_TOOLS:-$sdk/build-tools/35.0.0}:$PATH"
api="${ANDROID_JAR:-$sdk/platforms/android-35/android.jar}"
fetch() {
  if [ ! -f "$out/$1" ]; then curl -fsSL "$2" -o "$out/$1.part"; mv "$out/$1.part" "$out/$1"; fi
  echo "$3  $out/$1" | sha256sum -c -
}
fetch jsch.jar https://repo.maven.apache.org/maven2/com/github/mwiede/jsch/2.28.9/jsch-2.28.9.jar c474d2eaebc8b7d9ff019d9bec37ede5d8d9a102ceae5fcec39b79cee0402c98
fetch xterm.tgz https://registry.npmjs.org/@xterm/xterm/-/xterm-5.5.0.tgz bd954fa721872170188cc5d7e83e88db3c83c9a18a4e8d24c2783d26491f59d2
fetch fit.tgz https://registry.npmjs.org/@xterm/addon-fit/-/addon-fit-0.10.0.tgz 917ac44972453d5eed52edc1e50260c76398ce48cf2290c2e60671102bba0b33
tmp=$(mktemp -d "$out/build.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp"/{classes,dex,java}
cp -r assets "$tmp/"
tar -xOf "$out/xterm.tgz" package/lib/xterm.js > "$tmp/assets/xterm.js"
tar -xOf "$out/xterm.tgz" package/css/xterm.css > "$tmp/assets/xterm.css"
tar -xOf "$out/fit.tgz" package/lib/addon-fit.js > "$tmp/assets/fit.js"
for lib in xterm fit; do tar -xOf "$out/$lib.tgz" package/LICENSE > "$tmp/assets/$lib.LICENSE"; done
unzip -p "$out/jsch.jar" 'META-INF/LICENSE*' > "$tmp/assets/jsch.LICENSE"
aapt2 compile --dir res -o "$tmp/res.zip"
aapt2 link ${AAPT_FLAGS:-} -I "${ANDROID_RESOURCES:-$api}" --manifest AndroidManifest.xml --java "$tmp/java" -A "$tmp/assets" -o "$tmp/app.apk" "$tmp/res.zip"
javac -encoding UTF-8 --release 8 -cp "$api:$out/jsch.jar" -d "$tmp/classes" src/*.java "$tmp/java/io/sshkeeper/mobile/R.java"
jar cf "$tmp/classes.jar" -C "$tmp/classes" .
dex=(d8)
if [ -n "${R8_JAR:-}" ]; then dex=(java -cp "$R8_JAR" com.android.tools.r8.D8); fi
"${dex[@]}" --lib "$api" --min-api 30 --output "$tmp/dex" "$tmp/classes.jar" "$out/jsch.jar"
(cd "$tmp/dex" && zip -q -0 ../app.apk classes*.dex)
zipalign -f 4 "$tmp/app.apk" "$tmp/aligned.apk"
if [ -n "${ANDROID_RELEASE_KEYSTORE:-}" ]; then
  key="$ANDROID_RELEASE_KEYSTORE"
  password=env:ANDROID_RELEASE_PASSWORD
  : "${ANDROID_RELEASE_PASSWORD:?Set ANDROID_RELEASE_PASSWORD for release signing}"
else
  password=pass:android
  mkdir -p "$out/signing"
  chmod 700 "$out/signing"
  key="$out/signing/local.p12"
  if [ ! -f "$key" ]; then
    umask 077
    keytool -genkeypair -keystore "$key" -storepass android -keypass android -alias local -keyalg RSA -keysize 3072 -validity 3650 -dname "CN=SSH Keeper Local"
  fi
  chmod 600 "$key"
fi
sign=(apksigner)
if [ -n "${APKSIGNER_JAR:-}" ]; then sign=(java -cp "$APKSIGNER_JAR:$(dirname "$APKSIGNER_JAR")/apksig.jar" com.android.apksigner.ApkSignerTool); fi
apk="$out/ssh-keeper-android.apk"
"${sign[@]}" sign --ks "$key" --ks-pass "$password" --out "$apk" "$tmp/aligned.apk"
"${sign[@]}" verify --verbose "$apk"
sha256sum "$apk"
