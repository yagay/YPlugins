#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
id="${1:?plugin id required}"
[[ "$id" =~ ^[a-z][a-z0-9_-]{0,63}$ ]] || exit 2
: "${ANDROID_JAR:?path to API 37 android.jar}"
: "${D8:?path to Android build-tools d8}"
: "${YCOMMON_CORE_JAR:?path to pinned YCommon common-core classes.jar}"
dir="plugins/$id"
test -d "$dir/src/main/java"
test -f "$dir/manifest.json"
python3 - "$dir/manifest.json" "$id" <<'PY'
import json,sys
m=json.load(open(sys.argv[1]))
assert m['id']==sys.argv[2] and m['pluginApi']==1 and m['versionCode']>0
PY
out="build/$id"
mkdir -p "$out/classes" "$out/dex"
rm -rf "$out/classes" "$out/dex"
mkdir -p "$out/classes" "$out/dex"
find "$dir/src/main/java" -type f -name '*.java' | sort > "$out/sources"
test -s "$out/sources"
javac --release 17 -classpath "$ANDROID_JAR:$YCOMMON_CORE_JAR" -d "$out/classes" @"$out/sources"
jar cf "$out/plugin.jar" -C "$out/classes" .
"$D8" --min-api 31 --lib "$ANDROID_JAR" --classpath "$YCOMMON_CORE_JAR" --output "$out/dex" "$out/plugin.jar"
test -f "$out/dex/classes.dex"
test "$(find "$out/dex" -name '*.dex' | wc -l)" -eq 1
cp "$dir/manifest.json" "$out/manifest.json"
printf 'Unsigned payload compiled: %s\n' "$out"
