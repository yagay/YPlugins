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
assert m['id']==sys.argv[2] and m['pluginApi']==2 and isinstance(m['capabilities'], list) and m['versionCode']>0
PY
out="build/$id"
mkdir -p "$out/classes" "$out/dex"
rm -rf "$out/classes" "$out/dex" "$out/extras" "$out/generated-r" "$out/compiled-res.zip" "$out/resource-manifest.xml"
mkdir -p "$out/classes" "$out/dex"
# V2 extras are separately signed by the offline signer. Never bundle runtime SDK classes.
mkdir -p "$out/extras" "$out/generated-r"
if [[ -d "$dir/src/main/res" ]]; then
    AAPT2="$(dirname "$D8")/aapt2"
    if [[ ! -x "$AAPT2" && -x "${AAPT2}.exe" ]]; then AAPT2="${AAPT2}.exe"; fi
    test -x "$AAPT2"
    package="com.yagay.yplugins.${id//-/_}.resources"
    if [[ -f "$dir/resource-package.txt" ]]; then package=$(cat "$dir/resource-package.txt"); fi
    [[ "$package" =~ ^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$ ]] || exit 2
    printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="%s"><application android:hasCode="false"/></manifest>\n' "$package" > "$out/resource-manifest.xml"
    "$AAPT2" compile --dir "$dir/src/main/res" -o "$out/compiled-res.zip"
    "$AAPT2" link -I "$ANDROID_JAR" --manifest "$out/resource-manifest.xml" --min-sdk-version 31 \
        --target-sdk-version 37 --java "$out/generated-r" -o "$out/extras/resources.apk" "$out/compiled-res.zip"
fi
if [[ -d "$dir/src/main/assets" ]]; then
    test -z "$(find "$dir/src/main/assets" -type l -print -quit)"
    cp -R "$dir/src/main/assets" "$out/extras/assets"
fi
if [[ -d "$dir/src/main/jniLibs" ]]; then
    test -z "$(find "$dir/src/main/jniLibs" -type l -print -quit)"
    if [[ -d "$dir/src/main/jniLibs/arm64-v8a" ]]; then
        mkdir -p "$out/extras/lib"
        cp -R "$dir/src/main/jniLibs/arm64-v8a" "$out/extras/lib/arm64-v8a"
    fi
fi
python3 - "$out/extras" <<'PYEXTRAS'
from pathlib import Path
import sys,re
root=Path(sys.argv[1]); total=0; count=0
for file in root.rglob('*'):
    if file.is_symlink(): raise SystemExit("Symlink in plugin extras")
    if not file.is_file(): continue
    name=file.relative_to(root).as_posix()
    valid=(name=='resources.apk' or re.fullmatch(r'lib/arm64-v8a/lib[A-Za-z0-9_.-]+\.so',name) or
           (name.startswith('assets/') and all(re.fullmatch(r'[A-Za-z0-9_.-]+',x) and x not in {'.','..'} for x in name.split('/'))))
    size=file.stat().st_size; total+=size; count+=1
    if not valid or len(name)>240 or size>32*1024*1024 or total>48*1024*1024 or count>512:
        raise SystemExit("Invalid extra: "+name)
PYEXTRAS
sources=()
for lang in java kotlin; do
    if [[ -d "$dir/src/main/$lang" ]]; then sources+=("$dir/src/main/$lang"); fi
done
if grep -REn 'com\.yagay\.(suite|ysuite|yui)\.|io\.github\.libxposed|de\.robv\.android\.xposed' "${sources[@]}"; then
    echo "Old host or raw framework reference forbidden" >&2; exit 1
fi
if [[ -d "$dir/src/main/kotlin" ]]; then
    : "${GRADLE:=gradle}"
    "$GRADLE" -p tools/payload-compiler --no-daemon :assembleRelease \
        -PpayloadDir="$(realpath "$dir")" -PhostedClasspath="$(realpath "$YCOMMON_HOSTED_CLASSPATH")" -PgeneratedR="$(realpath "$out/generated-r")"
    aar=tools/payload-compiler/build/outputs/aar/hosted-payload-release.aar
    test -f "$aar"
    unzip -p "$aar" classes.jar > "$out/plugin.jar"
else
    find "$dir/src/main/java" "$out/generated-r" -type f -name '*.java' | sort > "$out/sources"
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
