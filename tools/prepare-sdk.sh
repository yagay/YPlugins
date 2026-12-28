#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${YCOMMON_HOSTED_CLASSPATH:?destination for verified hosted SDK}"
commit=$(python3 -c 'import json; print(json.load(open("ycommon.lock.json"))["commit"])')
[[ "$commit" =~ ^[a-f0-9]{40}$ ]] || exit 2
if [[ -d "$YCOMMON_HOSTED_CLASSPATH" ]]; then
    python3 tools/check-hosted-sdk.py "$YCOMMON_HOSTED_CLASSPATH" >/dev/null
    echo "Using verified Common SDK $commit"
    exit 0
fi
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git clone https://github.com/yagay/YCommon.git "$work/YCommon"
git -C "$work/YCommon" checkout --detach "$commit"
test "$(git -C "$work/YCommon" rev-parse HEAD)" = "$commit"
gradle -p "$work/YCommon/common-build" publishSdk
gradle -p "$work/YCommon/common-gradle" publishAllPublicationsToSdkLocalRepository
gradle -p "$work/YCommon/templates/hosted-sdk" :app:ycommonDoctor :app:ycommonExportHostedClasspath \
    -PycommonRepository="$work/YCommon/common-build/build/sdk-repository"
exported="$work/YCommon/templates/hosted-sdk/app/build/ycommon/hosted-classpath"
printf '%s\n' "$commit" > "$exported/sdk.commit"
python3 tools/check-hosted-sdk.py "$exported" >/dev/null
mkdir -p "$(dirname "$YCOMMON_HOSTED_CLASSPATH")"
mv "$exported" "$YCOMMON_HOSTED_CLASSPATH"
