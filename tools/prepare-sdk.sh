#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${YCOMMON_HOSTED_CLASSPATH:?destination for verified hosted SDK}"
: "${YCOMMON_HOST_PROJECT:?path to the matching YPlugs checkout}"
host=$(realpath "$YCOMMON_HOST_PROJECT")
python3 - "$host/ycommon.lock.json" <<'LOCK'
import json, sys
with open(sys.argv[1]) as host_file, open("ycommon.lock.json") as plugin_file:
    if json.load(host_file) != json.load(plugin_file):
        raise SystemExit("YPlugs and YPlugins must lock the same Common SDK")
LOCK
host_commit=$(git -C "$host" rev-parse HEAD)
python3 - "$host_commit" <<'HOSTLOCK'
import json, sys
lock = json.load(open("yplugs.lock.json"))
commit = lock["commit"]
if not isinstance(commit, str) or len(commit) != 40 or any(c not in "0123456789abcdef" for c in commit):
    raise SystemExit("Invalid YPlugs lock commit")
if commit != sys.argv[1]:
    raise SystemExit("YPlugs host commit differs from yplugs.lock.json")
HOSTLOCK
commit=$(python3 -c 'import json; print(json.load(open("ycommon.lock.json"))["commit"])')
[[ "$commit" =~ ^[a-f0-9]{40}$ ]] || exit 2
if [[ -d "$YCOMMON_HOSTED_CLASSPATH" ]]; then
    python3 tools/check-hosted-sdk.py "$YCOMMON_HOSTED_CLASSPATH" >/dev/null
    test "$(cat "$YCOMMON_HOSTED_CLASSPATH/host.commit")" = "$host_commit"
    echo "Using verified YPlugs classpath for Common SDK $commit"
    exit 0
fi
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git clone https://github.com/yagay/YCommon.git "$work/YCommon"
git -C "$work/YCommon" checkout --detach "$commit"
test "$(git -C "$work/YCommon" rev-parse HEAD)" = "$commit"
gradle -p "$work/YCommon/common-build" publishSdk
gradle -p "$work/YCommon/common-gradle" publishAllPublicationsToSdkLocalRepository
gradle -p "$host" :app:ycommonDoctor :app:ycommonExportHostedClasspath \
    -PycommonRepository="$work/YCommon/common-build/build/sdk-repository"
exported="$host/app/build/ycommon/hosted-classpath"
printf '%s\n' "$host_commit" > "$exported/host.commit"
printf '%s\n' "$commit" > "$exported/sdk.commit"
python3 tools/check-hosted-sdk.py "$exported" >/dev/null
mkdir -p "$(dirname "$YCOMMON_HOSTED_CLASSPATH")"
cp -R "$exported" "$YCOMMON_HOSTED_CLASSPATH"
