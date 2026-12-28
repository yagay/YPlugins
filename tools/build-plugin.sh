#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
id="${1:?plugin id required}"
[[ "$id" =~ ^[a-z][a-z0-9_-]{0,63}$ ]] || exit 2
: "${ANDROID_JAR:?path to API 37 android.jar}"
: "${D8:?path to Android build-tools d8}"
: "${YCOMMON_HOSTED_CLASSPATH:?complete Common hosted SDK inventory}"
classpath=$(python3 tools/check-hosted-sdk.py "$YCOMMON_HOSTED_CLASSPATH")
IFS=: read -r -a jars <<< "$classpath"
d8cp=()
for jar in "${jars[@]}"; do d8cp+=(--classpath "$jar"); done
dir="plugins/$id"
test -d "$dir/src/main/java" || test -d "$dir/src/main/kotlin"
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
# Native resources and native libraries are not supported by the current DEX bundle format.
for extra in res assets jniLibs; do
    if [[ -d "$dir/src/main/$extra" ]]; then
        echo "Hosted resource/native contract not implemented: $extra" >&2; exit 1
    fi
done
sources=()
for lang in java kotlin; do
    if [[ -d "$dir/src/main/$lang" ]]; then sources+=("$dir/src/main/$lang"); fi
done
if grep -REn 'com\.yagay\.(suite|ysuite|yui)\.|io\.github\.libxposed|de\.robv\.android\.xposed' "${sources[@]}"; then
    echo "Old host or raw framework reference forbidden" >&2; exit 1
fi
if [[ -d "$dir/src/main/kotlin" ]]; then
    gradle -p tools/payload-compiler --no-daemon :assembleRelease \
        -PpayloadDir="$(realpath "$dir")" -PhostedClasspath="$(realpath "$YCOMMON_HOSTED_CLASSPATH")"
    aar=tools/payload-compiler/build/outputs/aar/hosted-payload-release.aar
    test -f "$aar"
    unzip -p "$aar" classes.jar > "$out/plugin.jar"
else
    find "$dir/src/main/java" -type f -name '*.java' | sort > "$out/sources"
    test -s "$out/sources"
    javac --release 17 -classpath "$ANDROID_JAR:$classpath" -d "$out/classes" @"$out/sources"
    jar cf "$out/plugin.jar" -C "$out/classes" .
fi
python3 tools/check-hosted-sdk.py "$YCOMMON_HOSTED_CLASSPATH" "$out/plugin.jar" >/dev/null
"$D8" --min-api 31 --lib "$ANDROID_JAR" "${d8cp[@]}" --output "$out/dex" "$out/plugin.jar"
test -f "$out/dex/classes.dex"
test "$(find "$out/dex" -name '*.dex' | wc -l)" -eq 1
python3 - "$dir/manifest.json" "$out/manifest.json" <<'PYMANIFEST'
import json,sys
manifest=json.load(open(sys.argv[1]))
manifest["sdkVersion"]=json.load(open("ycommon.lock.json"))["version"]
with open(sys.argv[2],"w") as f: json.dump(manifest,f,separators=(",",":"))
PYMANIFEST
printf 'Unsigned payload compiled: %s\n' "$out"
