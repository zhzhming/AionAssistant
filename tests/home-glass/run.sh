#!/bin/sh
# Run from repository root, with the 0.5.30 commit available locally.
set -eu
: "${ANDROID_HOME:?Set ANDROID_HOME}"
: "${1:?Specify emulator-N serial}"
case "$1" in emulator-[0-9]*) ;; *) exit 2;; esac
serial=$1
ad() { adb -s "$serial" "$@"; }
test "$(ad shell getprop ro.kernel.qemu)" = 1
test "$(ad shell getprop ro.build.version.sdk)" = 27
src=app/src/main/java/com/aion/assistant/ui/HomeGlassDrawable.java
sdk="$ANDROID_HOME/platforms/android-31/android.jar"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/classes"
git show "dfcc8cd616d7690dfcfd9c6e9562a8099e88b24b:$src" > "$tmp/base"
python3 -c 'import sys;print(open(sys.argv[1]).read().replace("HomeGlassDrawable", "ReferenceGlass"))' "$tmp/base" > "$tmp/ReferenceGlass.java"
javac -encoding UTF-8 --release 8 -cp "$sdk" -d "$tmp/classes" "$tmp/ReferenceGlass.java" "$src" tests/home-glass/GlassCheck.java
jar cf "$tmp/test.jar" -C "$tmp/classes" .
"$ANDROID_HOME/build-tools/30.0.3/d8" --min-api 27 --lib "$sdk" --output "$tmp/check.jar" "$tmp/test.jar"
remote=/data/local/tmp/aion-glass-$(basename "$tmp").jar
trap 'ad shell rm -f "$remote"; rm -rf "$tmp"' EXIT
ad push "$tmp/check.jar" "$remote" >/dev/null
ad shell "CLASSPATH=$remote app_process /system/bin com.aion.assistant.ui.GlassCheck compare"
