#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out="$(cd ../.. && pwd)/target/android"
mkdir -p "$out"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
sdk="$ANDROID_HOME"
export NDK_HOME="${NDK_HOME:-$sdk/ndk/27.2.12479018}"
export PATH="${BUILD_TOOLS:-$sdk/build-tools/35.0.0}:$PATH"
export KEEPER_ANDROID_ABI="${KEEPER_ANDROID_ABI:-arm64-v8a}"
case "$KEEPER_ANDROID_ABI" in
  arm64-v8a) suffix="" ;;
  x86_64) suffix="-x86_64" ;;
  *) echo "Unsupported KEEPER_ANDROID_ABI: $KEEPER_ANDROID_ABI" >&2; exit 1 ;;
esac

fetch() {
  if [ ! -f "$out/$1" ]; then curl -fsSL "$2" -o "$out/$1.part"; mv "$out/$1.part" "$out/$1"; fi
  echo "$3  $out/$1" | sha256sum -c -
}
fetch jsch.jar https://repo.maven.apache.org/maven2/com/github/mwiede/jsch/2.28.9/jsch-2.28.9.jar c474d2eaebc8b7d9ff019d9bec37ede5d8d9a102ceae5fcec39b79cee0402c98
fetch bcprov.jar https://repo.maven.apache.org/maven2/org/bouncycastle/bcprov-jdk18on/1.87/bcprov-jdk18on-1.87.jar 12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa
fetch xterm.tgz https://registry.npmjs.org/@xterm/xterm/-/xterm-5.5.0.tgz bd954fa721872170188cc5d7e83e88db3c83c9a18a4e8d24c2783d26491f59d2
fetch fit.tgz https://registry.npmjs.org/@xterm/addon-fit/-/addon-fit-0.10.0.tgz 917ac44972453d5eed52edc1e50260c76398ce48cf2290c2e60671102bba0b33
tmp=$(mktemp -d "$out/build.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
cp -r assets "$tmp/"
cp ../../packages/ui/theme.css "$tmp/assets/"
tar -xOf "$out/xterm.tgz" package/lib/xterm.js > "$tmp/assets/xterm.js"
tar -xOf "$out/xterm.tgz" package/css/xterm.css > "$tmp/assets/xterm.css"
tar -xOf "$out/fit.tgz" package/lib/addon-fit.js > "$tmp/assets/fit.js"
for lib in xterm fit; do tar -xOf "$out/$lib.tgz" package/LICENSE > "$tmp/assets/$lib.LICENSE"; done
unzip -p "$out/bcprov.jar" META-INF/LICENSE.md > "$tmp/assets/bcprov.LICENSE"
unzip -p "$out/jsch.jar" 'META-INF/LICENSE*' > "$tmp/assets/jsch.LICENSE"
(
  unset ANDROID_RELEASE_KEYSTORE ANDROID_RELEASE_PASSWORD
  npm --prefix ../desktop run build:android
  ./build-rust.sh
  export TAURI_ANDROID_LIBRARY_PATH="$(cat src-tauri/target/tauri-android-path)"
  export KEEPER_ASSETS="$tmp/assets"
  gradle --console plain "$@" :assembleRelease
)
zipalign -f -P 16 4 build/outputs/apk/release/ssh-keeper-release-unsigned.apk "$tmp/aligned.apk"
abis=$(unzip -Z1 "$tmp/aligned.apk" | awk -F/ '$1 == "lib" {print $2}' | sort -u)
if [[ "$abis" != "$KEEPER_ANDROID_ABI" ]]; then
  echo "Expected only $KEEPER_ANDROID_ABI in APK, found: $abis" >&2
  exit 1
fi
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
apk="$out/ssh-keeper-android$suffix.apk"
for arg in "$@"; do
  if [ "$arg" = "-PkeeperPreview" ]; then apk="$out/ssh-keeper-preview$suffix.apk"; fi
done
"${sign[@]}" sign --ks "$key" --ks-pass "$password" --out "$apk" "$tmp/aligned.apk"
"${sign[@]}" verify --verbose "$apk"
sha256sum "$apk"
