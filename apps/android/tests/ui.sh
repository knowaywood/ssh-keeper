#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
out="$PWD/target/android"
app="$PWD/apps/android"
mkdir -p "$out/robo"
cd "$out/robo"
fetch() {
  if [ ! -f "$1" ]; then curl -fsSL "$2" -o "$1.part"; mv "$1.part" "$1"; fi
  echo "$3  $1" | sha256sum -c -
}
google="${GOOGLE_MAVEN:-https://dl.google.com/dl/android/maven2}"
fetch core-1.13.0.aar "$google/androidx/core/core/1.13.0/core-1.13.0.aar" 1b96c8eb10c4b40283fdd6e9aa74ffff05fae4f15d54f61ba69d517fcd144695
fetch monitor-1.7.2.aar "$google/androidx/test/monitor/1.7.2/monitor-1.7.2.aar" 868cc120d10d024b886fa157e1e1eaee0e6a8e5d55e7f765ef41d8fc0fea775b
fetch espresso-idling-resource-3.6.1.aar "$google/androidx/test/espresso/espresso-idling-resource/3.6.1/espresso-idling-resource-3.6.1.aar" bc63a8780f1c707724e389f530cb2e1a6847da97f6a8114604c002aba2fd86ca
for lib in core-1.13.0 monitor-1.7.2 espresso-idling-resource-3.6.1; do
  unzip -p "$lib.aar" classes.jar > "$lib.jar"
done
sdk=android-all-15-robolectric-12650502.jar
fetch "$sdk" "https://repo.maven.apache.org/maven2/org/robolectric/android-all/15-robolectric-12650502/$sdk" 6c0670454f6fcee9f1b17aa393e81d71bf26e7e6ae7c5777ed3924b062191d5b
mvn -q -B -f "$app/tests/pom.xml" -Dmaven.repo.local="$PWD/repo" \
  org.apache.maven.plugins:maven-dependency-plugin:3.6.1:build-classpath -Dmdep.outputFile="$PWD/cp"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# The tests use Android framework themes and do not load packaged drawables.
echo 'package io.sshkeeper.mobile; public final class R { public static class style {public static final int KeeperDark=android.R.style.Theme_Material_NoActionBar, KeeperLight=android.R.style.Theme_Material_Light_NoActionBar;} public static class drawable {public static final int icon=android.R.drawable.ic_dialog_info;} }' >"$tmp/R.java"
cp="$tmp:$sdk:$out/jsch.jar:$out/bcprov.jar:core-1.13.0.jar:monitor-1.7.2.jar:espresso-idling-resource-3.6.1.jar:$(cat cp)"
javac -cp "$cp" -d "$tmp" "$tmp/R.java" "$app"/src/*.java "$app/tests/TauriActivity.java" "$app/tests/MobileTest.java"
java -Dssh.fixture="$app/tests/interactive.py" -Drobolectric.usePreinstrumentedJars=false -Drobolectric.offline=true \
  -Drobolectric.dependency.dir="$PWD" -cp "$cp" org.junit.runner.JUnitCore io.sshkeeper.mobile.MobileTest
