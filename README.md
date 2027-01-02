# YPlugins
Independent business plugins for the YCommon hosted SDK and YPlugs. Active payloads have no independent Android/LSPosed entry, but each plugin keeps a host-neutral `attach(Context, PluginHost)` + `PluginContent(PluginHost)` seam so it can be extracted into a standalone app without rewriting its Compose UI or business logic. The old YSuite framework is **not** part of the new build. The eleven imported pinned source trees under `plugins/*/feature` (and related source assets) are migration references, not enabled plugins.

Non-built legacy trees are marked with `NOT_BUILT` markers: `plugins/*/feature`,
`plugins/ydownload/rebuilt`, `plugins/yfiles/rebuilt` and `plugins/yfloat/ppocr-sdk`.
The builder never compiles, packages or signs anything under those directories.

The active build discovers only `plugins/<id>/manifest.json` and `plugins/<id>/src/main/java` (or `src/main/kotlin`). It compiles changed plugins to independent single-DEX payloads. All eleven plugins (YDiag, YDownload, YEntryCleaner, YFiles, YFloat, YMiniGuard, YNFC, YNotify, YParam, YPower and YTaskManager) now use Compose-only hosted pages backed by Common YHostedComposePlugin; zero remain reference-only. YDiag provides a Compose diagnostic page and basic target lifecycle, Intent and WebView observation via Common. Compile/audit completion is not a substitute for hardware validation: YNotify notification/UI-event capture, YTaskManager root/network/SWAP sampling and YPower hosted target registration and probes have been exercised on device, while the remaining plugin pages and OEM-specific paths still require per-device verification.

Bundle format: signed ZIP containing manifest.json, classes.dex and signature.sig; V2 optionally contains resources.apk, assets/ and ARM64 native libraries; signature uses the same RSA/EC signer as the host APK. Use tools/SignPlugin.java with a local PKCS12 key, not a checked-in credential. CI creates unsigned payloads only, not installable signed packages. See YCommon YHostedBundle and YHostedPlugin interfaces. No business plugin uses libxposed directly in the new build.


## Shared SDK contract
Every active plugin builds against the complete `hosted-full` runtime exported
by pinned YCommon 1.0.0-rc.40: core, ui, hook, hook-modern, dexkit, media,
services, web, androidx, compose, files, sync, security, package and their transitive shared libraries. No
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
previous signed generation for rollback. YDiag uses Common's diagnostic classifier and persistent settings as well as bounded current/historical process log collectors, rendered through Compose hosted components.

YTaskManager has a Compose hosted process browser: Common Root
authorization with explicit host root probing, bounded process/RSS enumeration,
PID-reuse-aware CPU samples, unprivileged RAM, per-UID download/upload rates,
SWAP metrics and history, lifecycle-aware sampling that only refreshes while the
page is resumed, filtering/sorting and explicit confirmed user-app force stop.
The hosted migration is complete and the core sampling/network/SWAP paths have
been exercised on device; OEM-specific GPU/full history parity remains
incremental.

For local SDK preparation set `YCOMMON_HOSTED_CLASSPATH` to a new directory
and set `YCOMMON_HOST_PROJECT` to the matching YPlugs checkout. Run
`bash tools/prepare-sdk.sh` with Android SDK and Gradle installed. The export
comes from the actual host and the two Common lock files must match.
CI caches this verified complete classpath by the exact Common lock; normal
updates to one plugin reuse it and rebuild only that plugin. SDK lock or
compiler changes rebuild every active plugin. No other plugin version is
changed by a business plugin-only update.

All active plugin pages are Compose-only: every entry implements com.yagay.common.compose.YHostedComposePlugin and renders YHostedContent with YPage, YSection, YHostedActionRow, YHostedSwitchRow, YHostedChoiceRow, YHostedPromptDialog, YHostedConfirmDialog, YHostedFormDialog, YHostedResultPanel, YHostedActionSheet and the shared common-compose components from YCommon rc.40. No plugin uses YHostedViews, createPage or native widget dialogs; tools/audit-migration.py enforces the Compose-only contract. The YPlugs host renders each page through YHostedPluginPage. This is checked separately from build success and business completeness.

Plugin capability permissions are managed from each plugin card in the YPlugs plugin management page: the permissions & maintenance row opens the unified permissions & maintenance sheet (per-capability grants, rollback, uninstall). The YPlugs Permissions page only lists host/system permissions. Hosted plugin pages render only business UI and expose no permission or log actions. Shared `PluginPermissionContent` remains available for standalone apps that need their own permission screen.

All plugins now declare `host_events` for target-refresh and host capability
events, and guard the event bus so a missing grant degrades cleanly. Plugins
that copy diagnostics declare `clipboard` and use
YHostedDeviceService.writeClipboard/readClipboard; YDownload reads active
network state through YHostedDeviceService.network(); YDiag, YNotify and YParam
read the installed-app catalog through YHostedDeviceService.apps() with a
PackageManager fallback. YFiles uses YHostedFileService for SHA-256 and
hex previews instead of its own digest/hex loops.

YNotify uses the host-owned notification listener through the Common opt-in feed. Capture and content are disabled by default; content uses Common Android Keystore encryption. The embedded history has package filters, paging, explicit retention and clearing, DB v2 encrypted metadata, posted/removed lifecycle deduplication, startup repair/reclassification, expanded kind/event filters (including Toast/Dialog/Popup/Snackbar/Heads-up/Banner/SystemUI UI events), and detail metadata. Accessibility UI events come through the host event bus with the accessibility capability; legacy encrypted payloads remain readable with defaulted metadata.

YFiles uses the Common-host-owned SAF directory picker and persistent grants, with embedded navigation, search, folder creation, rename, delete and explicit file open. SHA-256 hashing and hex previews come from YHostedFileService; clipboard copies use YHostedDeviceService. Original remote/root providers and transfer/picker hooks remain incomplete.

Privileged host capabilities (Perfetto, atrace, security/process audits, explicit NFC controller toggle, legacy config probe, OCR engine slot) are implemented in the YPlugs host and invoked through the shared `PluginHost.call` boundary, which uses YCommon's `YHostedCapabilityClient` and `YHostedCapabilityBroker` (`ycommon.capability`) in hosted mode; no extra IPC or host framework class is bundled into plugins. `yplugs.lock.json` pins the YPlugs host commit, and `prepare-sdk.sh` rejects a mismatched host checkout.

## Standalone extraction seam
All active plugins share `shared/src/main/kotlin/com/yagay/yplugins/shared/PluginHost.kt`, compiled into every payload by `tools/payload-compiler/build.gradle`; hosted capability calls go through YCommon's `YHostedCapabilityClient`.

- `PluginHost` is the only boundary plugins use for YPlugs-specific behavior: capability grants, host RPC calls, system-settings routing, clipboard, installed-app queries and background-worker registration. Shared `services`/`common` remain the YCommon SDK surface.
- `HostedPluginHost` wraps `YHostedServices.forPlugin(common, access)` and preserves the existing YPlugs hosted behavior. The legacy `YHostedComposePlugin.start(...)`/`YHostedContent(...)` contract remains implemented by every plugin.
- Every plugin implements the shared `SplittablePlugin` interface (`attach` + `PluginContent`), so a standalone app shell can treat any plugin uniformly. Standalone-only permission and LSPosed/root log panels live in shared code; hosted plugin pages keep only business UI and rely on YPlugs' centralized permissions and per-plugin log management.
- To split a plugin into a standalone app: create an Android app module that depends on the pinned YCommon hosted SDK, instantiate the plugin, call `plugin.attach(application, StandalonePluginHost(...))` (or a custom `PluginHost`), and render `plugin.PluginContent(host)` inside Compose. `StandalonePluginHost` supplies standard Android clipboard/settings/package-list fallbacks and a `capabilityHandler` hook for privileged calls; `PluginPermissionContent` renders a standalone permission screen from `PluginCapability` metadata.
- LSPosed/Xposed target hooks and root/overlay/accessibility/system-server capabilities remain host responsibilities and must be supplied by the standalone app's `PluginHost` implementation.

## LSPosed and root log reader
`shared/src/main/kotlin/com/yagay/yplugins/shared/PluginRootLogs.kt` provides bounded readers and a shared Compose panel (`PluginRootLogPanel`) for standalone app shells. Hosted plugin pages do not render standalone log or permission panels or actions; hosted mode uses YPlugs' per-plugin log management and centralized permissions. The standalone reader reads the newest `/data/adb/lspd/log/*.log` files plus LSPosed/Xposed logcat, and reads root/module logcat, dmesg and the newest Magisk/KernelSU/APatch logs through `PluginHost.runRoot`. Root access is capability-gated: a standalone app must declare and grant `root`. The command output is bounded before display.

## Per-plugin backup and restore
Each plugin implements `SplittablePlugin.backupData()` and `restoreData(backup)` next to `diagnosticSnapshot()`. `shared/src/main/kotlin/com/yagay/yplugins/shared/PluginBackup.kt` defines the host-neutral envelope (`format: yplugins.plugin-backup`, `version: 1`, `pluginId`, `payload.config`, optional `payload.data`), exports `YConfigStore` snapshots, validates backup types before patching config with CAS retries, and returns structured JSON restore results. Plugins own their portable data so hosted and standalone builds share the same implementation: all eleven include their configuration (excluding volatile runtime keys); YDiag also includes local monitor sessions, YNotify includes decrypted notification history (re-encrypted with the local keystore on restore), and YDownload includes download task metadata (sealed fields are re-encrypted on restore). Plugin runtime logs are not included; use log export for those. YPlugs exposes a `Backup & restore` row on every plugin card next to `Logs`: backup writes a JSON document to a user-chosen file, and restore validates the envelope, asks for confirmation, restores the plugin data, and restarts the plugin. Standalone shells can call the same `SplittablePlugin` methods directly and provide their own file UI; reload or re-attach the plugin after a successful restore. Backup documents can contain account tokens, download URLs and notification history, so keep them private. Limits: 32M characters per envelope, 50000 notification rows / 24M characters for YNotify history, 16M characters for YDiag sessions, and 5000 tasks for YDownload.

## Runtime status overview and host evidence
All eleven plugins open on an `Overview` status page built from shared `PluginStatusOverview` (`shared/src/main/kotlin/com/yagay/yplugins/shared/PluginStatus.kt` and `PluginStatusUi.kt`). The page uses the YPlugs status visual language: a summary status pill, non-zero feature state counts, a filterable feature-details dialog, tonal collapsible groups with value rows, and a refresh action. It is read-only and exposes no permission or log management actions. Feature states distinguish plugin-local facts (`Local`), disabled features (`Off`), setup gaps (`Needs setup`), configured-but-unverified features (`Ready · unverified`), observed target evidence (`Observed`), partial support, unsupported hardware and errors.

YPlugs publishes two snapshots under `filesDir/plugin-status/` for hosted plugins in the same process: `host-status.json` (per-plugin lifecycle, framework connection, rule sync, target scope packages, the global LSPosed scope packages and capability grants) and `host-evidence.json` (recent bounded target events collected from Root logcat for `YDiagTrace`, `YNotifyTrace`, `YNfcTrace`, `YGuardTrace`, `YEntryTrace` and `YPowerTrace`). Each plugin overview lists the target scopes the plugin requires (for example `system` for YNotify/YEntryCleaner/YMiniGuard, `com.android.systemui` for YNotify, `com.android.nfc` for YNFC, DocumentsUI for YFiles, and the configured Circle package for YFloat) together with any user-configured targets, and shows an explicit state for each package: `Active` when the target process is running, `Connected · inactive` when LSPosed granted the scope but the target process is not running, `Not connected` when the scope is not granted, `Not installed` when the target package is missing, and `Not configured`/`Not required` when the plugin has no target scope yet. The overview also shows whether the plugin itself is active. Plugins read these snapshots directly through `PluginStatusHost`, so no YCommon classes or shared plugin classes are bundled into the host. Without Root or without target events, the evidence group states that no target evidence has been collected yet; it never claims a target process is currently alive. Standalone shells show the host group as standalone and skip the host snapshots.

## Per-plugin logs and central log center
`PluginLogStore` writes one bounded append-only runtime log per plugin to `filesDir/plugin-logs/<pluginId>.log` (hosted and standalone), keeping up to 16 MB / 100000 lines per plugin. Host export reads up to 32 MB of plugin runtime log, the log preview reads 256 KB, diagnostic snapshots are capped at 128 KB, and LSPosed/root log reads are capped at 512 KB. `HostedPluginHost`/`StandalonePluginHost` record host-boundary calls and explicit plugin log lines; plugin operation logs mirror into the same file. Hosted plugin pages do not render any log UI or log actions. YPlugs manages logs from each plugin card in the plugin management page: it previews that plugin's log, exports its complete log (plugin runtime log + plugin diagnostic snapshot + current LSPosed logs + current root logs) to a separate `.log` file, and clears it. Each plugin implements `SplittablePlugin.diagnosticSnapshot()` as a bounded read-only snapshot (config, recent operations, findings, cached diagnostics, etc.); the host invokes it reflectively for the export, and standalone shells can reuse the same snapshot. Standalone app shells add their own log UI with `PluginRootLogPanel` and the standalone host's log store. YPlugs Home diagnostics exports the YPlugs host complete log (host runtime logs + diagnostics + LSPosed/root logs).

Local builds use `tools/build_all_payloads.py` with `YCOMMON_HOSTED_CLASSPATH`, `ANDROID_JAR`, `D8` and `GRADLE` from the environment; it delegates to `tools/build-plugin.sh`, which runs manifest/extras/legacy-API/SDK-isolation checks plus `:testDebugUnitTest` for plugins with `src/test`. `tools/package_and_push_plugins.py` writes unsigned ZIPs to gitignored `dist_zip/`; `--push` is opt-in and reads the device serial from `ANDROID_SERIAL` or `--device`.
