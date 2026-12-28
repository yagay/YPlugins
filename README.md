# YPlugins
Independent business plugins for the YCommon hosted SDK and YPlugs. No independent Android/LSPosed entry. The old YSuite framework is **not** part of the new build. The eleven imported pinned source trees under `plugins/*/feature` (and related source assets) are migration references, not enabled plugins.

The active build discovers only `plugins/<id>/manifest.json` and `plugins/<id>/src/main/java`. It compiles changed plugins to independent single-DEX payloads. The first partial port, YDiag, provides a native diagnostic page and reads/owns runtime, logs and tasks via YCommon. Its original deep tracking, Perfetto and other capabilities are not yet ported. The other ten plugin directories still contain reference source only. Do not publish incomplete ports as replacements.

Bundle format: ZIP with exactly manifest.json, classes.dex and signature.sig; signature uses the same RSA/EC signer as the host APK. Use tools/SignPlugin.java with a local PKCS12 key, not a checked-in credential. CI creates unsigned payloads only, not installable signed packages. See YCommon YHostedBundle and YHostedPlugin interfaces. No business plugin uses libxposed directly in the new build.
