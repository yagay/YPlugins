# YPlugins
Independent business plugins for the YCommon hosted SDK and YPlugs. No independent Android/LSPosed entry. The old YSuite framework is **not** part of the new build. The eleven imported pinned source trees under `plugins/*/feature` (and related source assets) are migration references, not enabled plugins.

Non-built legacy trees are marked with `NOT_BUILT` markers: `plugins/*/feature`,
`plugins/ydownload/rebuilt`, `plugins/yfiles/rebuilt` and `plugins/yfloat/ppocr-sdk`.
The builder never compiles, packages or signs anything under those directories.

The active build discovers only `plugins/<id>/manifest.json` and `plugins/<id>/src/main/java` (or `src/main/kotlin`). It compiles changed plugins to independent single-DEX payloads. All eleven plugins (YDiag, YDownload, YEntryCleaner, YFiles, YFloat, YMiniGuard, YNFC, YNotify, YParam, YPower and YTaskManager) now have active partial hosted ports; zero remain reference-only. YDiag provides a native diagnostic page and basic target lifecycle, Intent and WebView observation via Common. Deep hooks, native target libraries, OCR models and device validation remain incomplete across the suite — do not publish incomplete ports as replacements.

Bundle format: signed ZIP containing manifest.json, classes.dex and signature.sig; V2 optionally contains resources.apk, assets/ and ARM64 native libraries; signature uses the same RSA/EC signer as the host APK. Use tools/SignPlugin.java with a local PKCS12 key, not a checked-in credential. CI creates unsigned payloads only, not installable signed packages. See YCommon YHostedBundle and YHostedPlugin interfaces. No business plugin uses libxposed directly in the new build.


## Shared SDK contract
Every active plugin builds against the complete `hosted-full` runtime exported
by pinned YCommon 1.0.0-rc.16: core, ui, hook, hook-modern, dexkit, media,
services, web, androidx, compose and their transitive shared libraries. No
Common/AndroidX/library class may be copied into a plugin payload. Build and
signing tasks verify the classpath inventory and version. All active plugins use
the typed Common host services, and no active plugin may import old YSuite or raw
Xposed APIs. The legacy feature trees remain migration inputs, not working hosted
plugins.

Mixed Kotlin/Java plugin sources now use a dedicated AGP payload compiler with
the exported Common classpath as compileOnly. Only the plugin's classes.jar
is passed as program code to D8. Resource APKs and generated R.java are built separately by aapt2; assets and ARM64 native libraries are emitted under build/<id>/extras for V2 signing. Pass this directory as the optional sixth argument to SignPlugin. YDiag uses its own translated resource table and Common shared UI. Resource/native load is host-side only; device validation is still required.

`python3 tools/audit-migration.py --require-complete` is the completion gate.
It intentionally fails while any of the original eleven business ports is
partial or reference-only. Regular payload CI reports this audit separately
from compiler success; compiling one plugin is not a complete migration.

Built payload manifests include the minimum SDK version from the pinned lock.
The signed host verifies the minimum before execution, and retains one
previous signed generation for rollback. YDiag uses Common's diagnostic
classifier and persistent settings as well as bounded current/historical
process log collectors.

YTaskManager now has an active hosted native process browser: Common Root
authorization, bounded process/RSS enumeration, PID-reuse-aware CPU samples,
unprivileged RAM, filtering/sorting, and explicit confirmed user-app force stop.
GPU/network details, full system history and remaining original UI still need
porting; this is marked partial in the migration audit.

For local SDK preparation set `YCOMMON_HOSTED_CLASSPATH` to a new directory
and set `YCOMMON_HOST_PROJECT` to the matching YPlugs checkout. Run
`bash tools/prepare-sdk.sh` with Android SDK and Gradle installed. The export
comes from the actual host and the two Common lock files must match.
CI caches this verified complete classpath by the exact Common lock; normal
updates to one plugin reuse it and rebuild only that plugin. SDK lock or
compiler changes rebuild every active plugin. No other plugin version is
changed by a business plugin-only update.

All active native plugin pages use Common's YHostedViews alias and the Hosted
UI 2.0 component layer, whose theme, cards, controls, dialogs, search and list
styling come from common-ui. YDiag adds YHostedLogcatView, YHostedEvidenceView
and YHostedJsonTreeView; YTaskManager adds YHostedGaugeView and
YHostedLineChart. This is checked separately from build success and business
completeness.

All plugins now declare `host_events` for target-refresh and host capability
events, and guard the event bus so a missing grant degrades cleanly. Plugins
that copy diagnostics declare `clipboard` and use
YHostedDeviceService.writeClipboard/readClipboard; YDownload reads active
network state through YHostedDeviceService.network(); YDiag, YNotify and YParam
read the installed-app catalog through YHostedDeviceService.apps() with a
PackageManager fallback. YFiles uses YHostedFileService for SHA-256 and
hex previews instead of its own digest/hex loops.

YNotify uses the host-owned notification listener through the Common opt-in feed. Capture and content are disabled by default; content uses Common Android Keystore encryption. The embedded history has package filters, paging, explicit retention and clearing. Original Toast/UI events, revision repair and legacy database migration remain incomplete.

YFiles uses the Common-host-owned SAF directory picker and persistent grants, with embedded navigation, search, folder creation, rename, delete and explicit file open. SHA-256 hashing and hex previews come from YHostedFileService; clipboard copies use YHostedDeviceService. Original remote/root providers and transfer/picker hooks remain incomplete.

Privileged host capabilities (Perfetto, atrace, security/process audits, explicit NFC controller toggle, legacy config probe, OCR engine slot) are implemented in the YPlugs host and invoked by plugins through YCommon's `YEventBus` + `YScopedDiskCache` (`yplugs.capability`); no extra IPC or host framework class is bundled into plugins. `yplugs.lock.json` pins the YPlugs host commit, and `prepare-sdk.sh` rejects a mismatched host checkout.

Local builds use `tools/build_all_payloads.py` with `YCOMMON_HOSTED_CLASSPATH`, `ANDROID_JAR`, `D8` and `GRADLE` from the environment; it delegates to `tools/build-plugin.sh`, which runs manifest/extras/legacy-API/SDK-isolation checks plus `:testDebugUnitTest` for plugins with `src/test`. `tools/package_and_push_plugins.py` writes unsigned ZIPs to gitignored `dist_zip/`; `--push` is opt-in and reads the device serial from `ANDROID_SERIAL` or `--device`.
