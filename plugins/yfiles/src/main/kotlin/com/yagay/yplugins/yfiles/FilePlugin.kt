package com.yagay.yplugins.yfiles

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.util.Base64
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import android.provider.DocumentsContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import com.yagay.yplugins.shared.HostedPluginHost
import com.yagay.yplugins.shared.PluginBackup
import com.yagay.yplugins.shared.PluginHost
import com.yagay.yplugins.shared.SplittablePlugin
import com.yagay.yplugins.shared.PluginFeatureStatus
import com.yagay.yplugins.shared.PluginStatusGroup
import com.yagay.yplugins.shared.PluginStatusHost
import com.yagay.yplugins.shared.PluginStatusMetric
import com.yagay.yplugins.shared.PluginStatusModel
import com.yagay.yplugins.shared.PluginStatusOverview
import com.yagay.yplugins.shared.PluginStatusRow
import com.yagay.yplugins.shared.PluginStatusState
import com.yagay.yplugins.shared.boundDiagnosticSnapshot
import com.yagay.common.compose.*
import com.yagay.common.hosted.YHostedAction
import com.yagay.common.hosted.YHostedAccordionSection
import com.yagay.common.hosted.YHostedDiffItem
import com.yagay.common.hosted.YHostedFileEntry
import com.yagay.common.hosted.YHostedFormField
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.YPluginProtocol
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedDocumentTree
import com.yagay.common.services.hosted.YHostedServices
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLConnection
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Embedded SAF file browser. Picker and persisted tree permissions belong to the manager. */
data class ExternalPluginInfo(val packageName: String, val serviceName: String, val label: String, val certificateSha256: String, val approved: Boolean)

class FilePlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class DirectorySnapshot(val item: YHostedDocumentTree.Item, val children: List<DirectorySnapshot>)
    private data class Transfer(val tree: Uri, val parent: Uri, val item: YHostedDocumentTree.Item, val move: Boolean)
    private data class Bookmark(val tree: String, val path: List<String>, val document: String, val label: String)
    private data class Conflict(val itemName: String, val replaceable: YHostedDocumentTree.Item?)
    private data class ZipRow(val path: String, val name: String, val directory: Boolean, val size: Long)
    private data class ZipState(val archiveName: String, val folderPath: String, val parentPath: String, val rows: List<ZipRow>, val canUp: Boolean)
    private data class TextDialog(val item: YHostedDocumentTree.Item, val text: String, val truncated: Boolean, val editable: Boolean)
    private data class PdfPreview(val title: String, val file: File, val page: Int, val pages: Int, val bitmap: Bitmap)
    private data class TarRow(val path: String, val name: String, val directory: Boolean, val size: Long, val offset: Long)
    private data class TarState(val archiveName: String, val rows: List<TarRow>)

    private data class UiState(
        val status: String = "",
        val rows: List<YHostedDocumentTree.Item> = emptyList(),
        val documentId: String = "",
        val treeSelected: Boolean = false,
        val pathDepth: Int = 0,
        val pending: Transfer? = null,
        val bookmarks: List<Bookmark> = emptyList(),
        val bookmarksOpen: Boolean = false,
        val bookmarkSelected: Bookmark? = null,
        val itemMenu: YHostedDocumentTree.Item? = null,
        val conflict: Conflict? = null,
        val confirmReplace: Boolean = false,
        val shaDialog: Pair<String, String>? = null,
        val hexDialog: Pair<String, String>? = null,
        val textDialog: TextDialog? = null,
        val reportDialog: Pair<String, String>? = null,
        val propsDialog: Pair<String, String>? = null,
        val zip: ZipState? = null,
        val zipDetail: ZipRow? = null,
        val pdfPreview: PdfPreview? = null,
        val tar: TarState? = null,
        val tarDetail: TarRow? = null,
        val remoteConnections: List<RemoteConnection> = emptyList(),
        val cloudAccounts: List<CloudAccount> = emptyList(),
        val remoteTitle: String = "",
        val remotePath: String = "",
        val remoteEntries: List<RemoteEntry> = emptyList(),
        val remoteCloud: Boolean = false,
        val shareStatus: String = "",
        val secondRows: List<YHostedDocumentTree.Item> = emptyList(),
        val secondPathLabel: String = "",
        val secondSelected: Boolean = false,
        val externalPlugins: List<ExternalPluginInfo> = emptyList(),
        val pickerStatus: String = ""
    )

    private val active = AtomicBoolean(false)
    private var common: YCommon? = null
    private var services: YHostedServices? = null
    private var config: YConfigStore? = null
    private var worker: YTaskScope? = null
    private var application: Context? = null
    private var request: AutoCloseable? = null
    private var tree: Uri? = null
    private val path = ArrayDeque<Uri>()
    private var pending: Transfer? = null
    private val generation = AtomicLong()
    private var zipIndex: ZipArchiveIndex? = null
    private var shareServer: LanShareServer? = null
    private var automationReceiver: BroadcastReceiver? = null
    private var secondRequest: AutoCloseable? = null
    private var secondTree: Uri? = null
    private val secondPath = ArrayDeque<Uri>()
    private val ui = MutableStateFlow(UiState())

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("yfiles", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.common = host.common
        this.application = application
        services = host.services
        val schema = LinkedHashMap<String, Any>()
        schema["tree"] = ""
        schema["bookmarks"] = "[]"
        schema["targets"] = ""
        schema["sort"] = "system"
        schema["direction"] = "system"
        schema["localOnly"] = false
        schema["allowMultiple"] = false
        schema["initialUri"] = ""
        schema["integrity"] = "{}"
        schema["connections"] = "[]"
        schema["clouds"] = "[]"
        schema["shareHttpPort"] = 8080
        schema["shareFtpPort"] = 2121
        schema["shareAllowLan"] = false
        schema["automationEnabled"] = false
        schema["pluginTrust"] = "{}"
        config = services!!.config("yfiles", schema)
        worker = YTaskScope("yfiles", 1, 8)
        active.set(true)
        val saved = config?.snapshot()?.values()?.text("tree", "") ?: ""
        if (saved.isNotEmpty()) tree = Uri.parse(saved)
        loadBookmarks()
        val initialValues = config?.snapshot()?.values()
        ui.update { it.copy(
            remoteConnections = RemoteConnection.decode(initialValues?.text("connections", "[]") ?: "[]"),
            cloudAccounts = CloudAccount.decode(initialValues?.text("clouds", "[]") ?: "[]")
        ) }
        registerAutomationReceiver(application)
        return AutoCloseable {
            try { automationReceiver?.let { application.unregisterReceiver(it) } } catch (_: Exception) { }
            automationReceiver = null
            active.set(false)
            try { shareServer?.stop() } catch (_: Exception) { }
            shareServer = null
            try { secondRequest?.close() } catch (_: Exception) { }
            secondRequest = null
            cancelPicker()
            worker?.close()
        }
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        val v = config?.snapshot()?.values() ?: return emptyList()
        val out = ArrayList<YHostedTargetSpec>()
        for (token in v.text("targets", "").split(Regex("[,;\\s]+"))) {
            if (token.isEmpty()) continue
            val pkg = token.split(":", limit = 2)[0]
            if (!YPluginProtocol.validPackage(pkg)) continue
            val target = LinkedHashMap<String, String>()
            target["enabled"] = "true"
            target["sort"] = v.text("sort", "system")
            target["direction"] = v.text("direction", "system")
            target["localOnly"] = v.flag("localOnly", false).toString()
            target["allowMultiple"] = v.flag("allowMultiple", false).toString()
            target["initialUri"] = v.text("initialUri", "")
            out.add(YHostedTargetSpec(pkg, token, FileTarget::class.java.name, target))
            if (out.size >= 32) break
        }
        return out
    }

    @Synchronized
    private fun cancelPicker() {
        val old = request
        request = null
        if (old != null) try { old.close() } catch (_: Exception) { }
    }

    private fun documentKey(uri: Uri): String = (uri.authority ?: "") + "/" + DocumentsContract.getDocumentId(uri)

    private fun currentItem(tree: YHostedDocumentTree, parent: Uri, item: Uri): YHostedDocumentTree.Item {
        return tree.list(parent).firstOrNull { it.uri() == item }
            ?: throw IOException("Source document is no longer available")
    }

    private fun snapshot(tree: YHostedDocumentTree, item: YHostedDocumentTree.Item, visitedDirectories: MutableSet<String>, depth: Int, count: IntArray): DirectorySnapshot {
        if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Transfer cancelled")
        count[0]++
        if (count[0] > 20_000 || depth > 64) throw IOException("Directory transfer limit exceeded")
        if (!item.directory()) return DirectorySnapshot(item, emptyList())
        if (!visitedDirectories.add(documentKey(item.uri()))) throw IOException("Repeated directory")
        val children = ArrayList<DirectorySnapshot>()
        for (child in tree.list(item.uri())) children.add(snapshot(tree, child, visitedDirectories, depth + 1, count))
        children.sortBy { documentKey(it.item.uri()) }
        return DirectorySnapshot(item, children.toList())
    }

    private fun keepBothName(original: String, source: Uri, destination: Uri, occupied: Set<String>): String {
        val input = source.toString() + "\u0000" + destination
        val suffix: String
        try {
            val hash = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
            val hex = StringBuilder()
            for (i in 0 until 6) hex.append(String.format(Locale.ROOT, "%02x", hash[i].toInt() and 0xff))
            suffix = hex.toString()
        } catch (e: java.security.NoSuchAlgorithmException) {
            throw IllegalStateException(e)
        }
        val dot = original.lastIndexOf('.')
        val base = if (dot > 0) original.substring(0, dot) else original
        val extension = if (dot > 0) original.substring(dot) else ""
        var name: String
        var attempt = 0
        do {
            val marker = " (copy-$suffix" + (if (attempt == 0) "" else "-$attempt") + ")"
            val ext = if (extension.length > 80) extension.substring(0, 80) else extension
            name = base.substring(0, minOf(base.length, 255 - marker.length - ext.length)) + marker + ext
            attempt++
        } while (occupied.contains(name))
        return name
    }

    private fun copyChildren(context: Context, target: YHostedDocumentTree, source: DirectorySnapshot, destination: Uri) {
        val used = HashSet<String>()
        for (child in source.children) {
            if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Transfer cancelled")
            val item = child.item
            var name = item.name()
            if (used.contains(name)) name = keepBothName(name, item.uri(), destination, used)
            used.add(name)
            if (item.directory()) copyChildren(context, target, child, target.createDirectory(destination, name))
            else copyFile(context, item.uri(), destination, name, item.mime())
        }
    }

    private fun copyDirectory(context: Context, target: YHostedDocumentTree, source: DirectorySnapshot, destination: Uri, name: String): Uri {
        val root = target.createDirectory(destination, name)
        var complete = false
        try {
            copyChildren(context, target, source, root)
            complete = true
            return root
        } finally {
            if (!complete) try {
                DocumentsContract.deleteDocument(context.contentResolver, root)
            } catch (_: Exception) {
                run { common?.log(5, "yfiles.incomplete_directory_cleanup_failed", null); pluginHost.log("WARN", "yfiles.incomplete_directory_cleanup_failed") }
            }
        }
    }

    private fun replaceFile(context: Context, tree: YHostedDocumentTree, destination: Uri, source: YHostedDocumentTree.Item, expected: YHostedDocumentTree.Item): Uri {
        val resolver = context.contentResolver
        val marker = UUID.randomUUID().toString()
        val staged = copyFile(context, source.uri(), destination, ".yfiles-new-$marker", source.mime())
        var backup: Uri? = null
        var installed: Uri? = null
        try {
            val matches = tree.list(destination).filter { expected.name() == it.name() }
            if (!active.get() || matches.size != 1 || expected != matches[0]) throw IOException("Replacement target changed")
            backup = DocumentsContract.renameDocument(resolver, expected.uri(), ".yfiles-backup-$marker")
            if (backup == null) throw IOException("Could not stage the existing target")
            try {
                installed = DocumentsContract.renameDocument(resolver, staged, expected.name())
                if (installed == null) throw IOException("Could not publish the replacement")
                val result = installed
                val published = tree.list(destination).any { result == it.uri() && expected.name() == it.name() }
                if (!published) throw IOException("Provider renamed the replacement unexpectedly")
            } catch (failure: Exception) {
                try {
                    if (installed != null) DocumentsContract.deleteDocument(resolver, installed)
                    if (DocumentsContract.renameDocument(resolver, backup, expected.name()) == null) throw IOException("Provider refused to restore the original")
                } catch (recovery: Exception) {
                    failure.addSuppressed(recovery)
                    run { common?.log(5, "yfiles.replace_recovery_failed", null); pluginHost.log("WARN", "yfiles.replace_recovery_failed") }
                    throw IOException("Replacement failed; look for .yfiles-backup-$marker", failure)
                }
                throw failure
            }
            try {
                if (!DocumentsContract.deleteDocument(resolver, backup)) run { common?.log(5, "yfiles.replace_backup_retained", null); pluginHost.log("WARN", "yfiles.replace_backup_retained") }
            } catch (_: Exception) {
                run { common?.log(5, "yfiles.replace_backup_retained", null); pluginHost.log("WARN", "yfiles.replace_backup_retained") }
            }
            return installed!!
        } finally {
            if (installed == null) try {
                DocumentsContract.deleteDocument(resolver, staged)
            } catch (_: Exception) {
                run { common?.log(5, "yfiles.replace_stage_retained", null); pluginHost.log("WARN", "yfiles.replace_stage_retained") }
            }
        }
    }

    private fun copyFile(context: Context, source: Uri, destination: Uri, name: String, mimeType: String?): Uri {
        val resolver = context.contentResolver
        val copy = DocumentsContract.createDocument(resolver, destination, mimeType ?: "application/octet-stream", name)
            ?: throw IOException("Destination provider refused file creation")
        var complete = false
        try {
            resolver.openInputStream(source)?.use { input ->
                resolver.openOutputStream(copy, "w")?.use { output ->
                    val bytes = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(bytes)
                        if (count == -1) break
                        if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Transfer cancelled")
                        output.write(bytes, 0, count)
                    }
                } ?: throw IOException("Document stream unavailable")
            } ?: throw IOException("Document stream unavailable")
            complete = true
            return copy
        } finally {
            if (!complete) try {
                DocumentsContract.deleteDocument(resolver, copy)
            } catch (_: Exception) {
                run { common?.log(5, "yfiles.incomplete_copy_cleanup_failed", null); pluginHost.log("WARN", "yfiles.incomplete_copy_cleanup_failed") }
            }
        }
    }

    private fun streamBytes(input: java.io.InputStream?, output: java.io.OutputStream?) {
        if (input == null || output == null) throw IOException("Document stream unavailable")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Operation cancelled")
            output.write(buffer, 0, count)
        }
    }

    private fun zipSegment(name: String?): String {
        if (name == null || name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\') || name.contains(':') || name.any { Character.isISOControl(it) }) {
            throw IOException("Unsafe archive entry name")
        }
        return name
    }

    private fun addToZip(resolver: android.content.ContentResolver, zip: ZipOutputStream, node: DirectorySnapshot, prefix: String) {
        if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Archive cancelled")
        val item = node.item
        val name = prefix + zipSegment(item.name()) + (if (item.directory()) "/" else "")
        val entry = ZipEntry(name)
        if (item.modified() > 0) entry.time = item.modified()
        zip.putNextEntry(entry)
        if (!item.directory()) resolver.openInputStream(item.uri())?.use { input -> streamBytes(input, zip) }
        zip.closeEntry()
        for (child in node.children) addToZip(resolver, zip, child, name)
    }

    private fun createZip(context: Context, treeUri: Uri, parent: Uri, selected: YHostedDocumentTree.Item) {
        val svc = services ?: throw IOException("no services")
        val tree = svc.openTree(context, treeUri)
        val item = currentItem(tree, parent, selected.uri())
        val source = snapshot(tree, item, HashSet(), 0, intArrayOf(0))
        val resolver = context.contentResolver
        val temporary = File.createTempFile("yfiles-", ".zip", context.cacheDir)
        var archive: Uri? = null
        var complete = false
        try {
            FileOutputStream(temporary).use { file ->
                ZipOutputStream(BufferedOutputStream(file)).use { zip ->
                    addToZip(resolver, zip, source, "")
                }
            }
            svc.openTree(context, treeUri)
            if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Archive cancelled")
            var name = item.name()
            if (name.length > 250) name = name.substring(0, 250)
            name += ".zip"
            val occupied = HashSet<String>()
            for (entry in tree.list(parent)) occupied.add(entry.name())
            if (occupied.contains(name)) name = keepBothName(name, item.uri(), parent, occupied)
            archive = DocumentsContract.createDocument(resolver, parent, "application/zip", name)
            if (archive == null) throw IOException("Provider refused archive creation")
            FileInputStream(temporary).use { input ->
                resolver.openOutputStream(archive, "w")?.use { output -> streamBytes(input, output) } ?: throw IOException("Document stream unavailable")
            }
            complete = true
        } finally {
            if (!temporary.delete()) run { common?.log(5, "yfiles.archive_cache_cleanup_failed", null); pluginHost.log("WARN", "yfiles.archive_cache_cleanup_failed") }
            if (!complete && archive != null) try {
                DocumentsContract.deleteDocument(resolver, archive)
            } catch (_: Exception) {
                run { common?.log(5, "yfiles.incomplete_archive_cleanup_failed", null); pluginHost.log("WARN", "yfiles.incomplete_archive_cleanup_failed") }
            }
        }
    }

    private fun checkArchiveActive() {
        if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Archive operation cancelled")
    }

    private fun stageZip(context: Context, source: Uri): File {
        val local = File.createTempFile("yfiles-read-", ".zip", context.cacheDir)
        var complete = false
        try {
            context.contentResolver.openInputStream(source)?.use { input ->
                FileOutputStream(local).use { output ->
                    var copied = 0L
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        checkArchiveActive()
                        copied += count
                        if (copied > ARCHIVE_BYTE_LIMIT) throw IOException("Archive exceeds size limit")
                        output.write(buffer, 0, count)
                    }
                }
            } ?: throw IOException("Archive unavailable")
            complete = true
            return local
        } finally {
            if (!complete && !local.delete()) run { common?.log(5, "yfiles.archive_cache_cleanup_failed", null); pluginHost.log("WARN", "yfiles.archive_cache_cleanup_failed") }
        }
    }

    private fun zipState(index: ZipArchiveIndex, folder: ZipArchiveIndex.Folder, archive: String): ZipState {
        val rows = index.entries(folder).map { ZipRow(it.path(), it.name(), it.directory(), it.size()) }
        return ZipState(archive, folder.path(), folder.parent(), rows, folder.path().isNotEmpty())
    }

    private fun browseZip(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        val sourceParent = path.lastOrNull() ?: return
        val treeUri = tree ?: return
        ui.update { it.copy(status = if (zh) "正在读取压缩包…" else "Reading ZIP…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val fs = services!!.openTree(context, treeUri)
                    val source = currentItem(fs, sourceParent, item.uri())
                    val local = stageZip(context, source.uri())
                    val index: ZipArchiveIndex
                    try {
                        ZipFile(local).use { archive -> index = ZipArchiveIndex.read(archive.entries()) }
                    } finally {
                        if (!local.delete()) run { common?.log(5, "yfiles.archive_cache_cleanup_failed", null); pluginHost.log("WARN", "yfiles.archive_cache_cleanup_failed") }
                    }
                    if (!active.get()) return@submit null
                    zipIndex = index
                    ui.update { it.copy(status = "", zip = zipState(index, index.root(), source.name())) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "无法打开压缩包" else "Could not open ZIP") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun openZipFolder(folderPath: String) {
        val index = zipIndex ?: return
        val folder = index.folder(folderPath) ?: return
        val archive = ui.value.zip?.archiveName ?: ""
        ui.update { it.copy(zip = zipState(index, folder, archive), zipDetail = null) }
    }

    private fun closeZip() {
        zipIndex = null
        ui.update { it.copy(zip = null, zipDetail = null) }
    }

    private fun extractZip(context: Context, treeUri: Uri, parent: Uri, selected: YHostedDocumentTree.Item) {
        val svc = services ?: throw IOException("no services")
        val tree = svc.openTree(context, treeUri)
        val source = currentItem(tree, parent, selected.uri())
        val resolver = context.contentResolver
        val local = stageZip(context, source.uri())
        var extraction: Uri? = null
        var complete = false
        val byteLimit = ARCHIVE_BYTE_LIMIT
        val buffer = ByteArray(64 * 1024)
        try {
            ZipFile(local).use { archive ->
                if (archive.size() > 20_000) throw IOException("Too many archive entries")
                var label = source.name()
                if (label.lowercase(Locale.ROOT).endsWith(".zip")) label = label.substring(0, label.length - 4)
                if (label.isBlank() || label == "." || label == "..") label = "Extracted ZIP"
                if (label.length > 250) label = label.substring(0, 250)
                val occupied = HashSet<String>()
                for (entry in tree.list(parent)) occupied.add(entry.name())
                if (occupied.contains(label)) label = keepBothName(label, source.uri(), parent, occupied)
                checkArchiveActive()
                val rootDir = tree.createDirectory(parent, label)
                extraction = rootDir
                val directories = HashMap<String, Uri>()
                directories[""] = rootDir
                val files = HashSet<String>()
                var written = 0L
                val entries = archive.entries()
                while (entries.hasMoreElements()) {
                    checkArchiveActive()
                    val entry = entries.nextElement()
                    val parts = zipPath(entry.name, entry.isDirectory)
                    val depth = if (entry.isDirectory) parts.size else parts.size - 1
                    var key = ""
                    var target = rootDir
                    for (index in 0 until depth) {
                        val segment = parts[index]
                        key += segment + "/"
                        if (files.contains(key.substring(0, key.length - 1))) throw IOException("Conflicting archive path")
                        var directory = directories[key]
                        if (directory == null) {
                            if (directories.size + files.size >= 20_000) throw IOException("Too many output items")
                            directory = tree.createDirectory(target, segment)
                            directories[key] = directory
                        }
                        target = directory
                    }
                    if (entry.isDirectory) continue
                    val name = parts[parts.size - 1]
                    if (directories.containsKey(key + name + "/") || !files.add(key + name)) throw IOException("Duplicate archive path")
                    if (directories.size + files.size > 20_000 || entry.size > byteLimit - written) throw IOException("Archive expansion limit")
                    val mime = URLConnection.guessContentTypeFromName(name)
                    val result = DocumentsContract.createDocument(resolver, target, mime ?: "application/octet-stream", name)
                        ?: throw IOException("Provider refused extracted file")
                    val crc = CRC32()
                    var size = 0L
                    archive.getInputStream(entry)?.use { input ->
                        resolver.openOutputStream(result, "w")?.use { output ->
                            while (true) {
                                val count = input.read(buffer)
                                if (count == -1) break
                                checkArchiveActive()
                                size += count
                                written += count
                                if (written > byteLimit) throw IOException("Archive expansion limit")
                                crc.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        } ?: throw IOException("Archive stream unavailable")
                    } ?: throw IOException("Archive stream unavailable")
                    if (size != entry.size || crc.value != entry.crc) throw IOException("Archive entry checksum mismatch")
                }
            }
            complete = true
        } finally {
            if (!local.delete()) run { common?.log(5, "yfiles.archive_cache_cleanup_failed", null); pluginHost.log("WARN", "yfiles.archive_cache_cleanup_failed") }
            if (!complete && extraction != null) try {
                if (!DocumentsContract.deleteDocument(resolver, extraction)) run { common?.log(5, "yfiles.incomplete_extraction_cleanup_failed", null); pluginHost.log("WARN", "yfiles.incomplete_extraction_cleanup_failed") }
            } catch (_: Exception) {
                run { common?.log(5, "yfiles.incomplete_extraction_cleanup_failed", null); pluginHost.log("WARN", "yfiles.incomplete_extraction_cleanup_failed") }
            }
        }
    }

    private fun loadBookmarks() {
        val list = ArrayList<Bookmark>()
        try {
            val entries = JSONArray(config?.snapshot()?.values()?.text("bookmarks", "[]") ?: "[]")
            for (i in 0 until entries.length()) {
                val entry = entries.optJSONObject(i) ?: continue
                val folders = entry.optJSONArray("path")
                val paths = ArrayList<String>()
                if (folders != null) for (j in 0 until folders.length()) paths.add(folders.optString(j))
                list.add(Bookmark(entry.optString("tree"), paths, entry.optString("document"), entry.optString("label")))
            }
        } catch (_: Exception) { }
        ui.update { it.copy(bookmarks = list) }
    }

    private fun saveBookmark(addition: JSONObject?, document: String, zh: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val snapshot = store.refresh()
                    val previous = JSONArray(snapshot.values().text("bookmarks", "[]"))
                    val updated = JSONArray()
                    for (i in 0 until previous.length()) {
                        val entry = previous.getJSONObject(i)
                        if (document != entry.getString("document")) updated.put(entry)
                    }
                    if (addition != null) updated.put(addition)
                    if (store.patch(snapshot.revision(), mapOf("bookmarks" to updated.toString())) == YConfigStore.Result.STALE) {
                        throw IllegalStateException("bookmarks changed")
                    }
                    loadBookmarks()
                    ui.update { it.copy(status = if (addition == null) (if (zh) "已移除收藏" else "Bookmark removed") else (if (zh) "已收藏" else "Bookmark saved")) }
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "无法保存收藏" else "Could not save bookmark") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveCurrentBookmark(zh: Boolean) {
        val document = path.lastOrNull() ?: return
        val currentTree = tree ?: return
        try {
            val savedPath = JSONArray()
            for (folder in path) savedPath.put(folder.toString())
            val item = JSONObject().put("tree", currentTree.toString())
                .put("path", savedPath).put("document", document.toString())
                .put("label", DocumentsContract.getDocumentId(document))
            saveBookmark(item, document.toString(), zh)
        } catch (_: Exception) {
            ui.update { it.copy(status = if (zh) "无法保存收藏" else "Could not save bookmark") }
        }
    }

    private fun openBookmarks(zh: Boolean) {
        loadBookmarks()
        val canBookmark = tree != null && path.isNotEmpty()
        if (ui.value.bookmarks.isEmpty() && !canBookmark) {
            ui.update { it.copy(status = if (zh) "还没有收藏" else "No bookmarks") }
        } else {
            ui.update { it.copy(bookmarksOpen = true) }
        }
    }

    private fun mimeForName(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith(".txt") || lower.endsWith(".log") || lower.endsWith(".md")) return "text/plain"
        if (lower.endsWith(".json")) return "application/json"
        if (lower.endsWith(".csv")) return "text/csv"
        if (lower.endsWith(".xml")) return "text/xml"
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html"
        return "application/octet-stream"
    }

    private fun readPrefix(context: Context, uri: Uri, max: Int): ByteArray {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() < max) {
                val count = input.read(buffer, 0, minOf(buffer.size, max - out.size()))
                if (count == -1) break
                if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("cancelled")
                out.write(buffer, 0, count)
            }
            return out.toByteArray()
        }
        throw IOException("stream unavailable")
    }

    private fun sha256(tree: YHostedDocumentTree, uri: Uri): String {
        val result = services!!.files(tree).sha256(uri)
        if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("cancelled")
        return result.hex()
    }

    private fun showSha256(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在计算 SHA-256…" else "Computing SHA-256…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val digest = sha256(services!!.openTree(context, tree!!), item.uri())
                    if (active.get()) {
                        try { pluginHost.writeClipboard("YFiles SHA-256", digest) } catch (_: SecurityException) { }
                        ui.update { it.copy(status = (if (zh) "SHA-256：" else "SHA-256: ") + digest, shaDialog = item.name() to digest) }
                    }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "计算 SHA-256 失败" else "SHA-256 failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun showTextPreview(context: Context, item: YHostedDocumentTree.Item, editable: Boolean, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在读取文本…" else "Reading text…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val bytes = readPrefix(context, item.uri(), 128 * 1024)
                    val truncated = bytes.size >= 128 * 1024
                    val text = String(bytes, StandardCharsets.UTF_8)
                    if (active.get()) {
                        ui.update { it.copy(status = "", textDialog = TextDialog(item, text, truncated, editable)) }
                    }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "读取文本失败" else "Text read failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveText(context: Context, item: YHostedDocumentTree.Item, text: String, zh: Boolean) {
        val data = text.toByteArray(StandardCharsets.UTF_8)
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val out = context.contentResolver.openOutputStream(item.uri(), "wt") ?: throw IOException("stream unavailable")
                    out.use { it.write(data) }
                    ui.update { it.copy(textDialog = null, status = if (zh) "已保存文本" else "Text saved") }
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "保存文本失败（检查写入授权）" else "Text save failed; check write grant") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun showHexPreview(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在读取十六进制…" else "Reading hex…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val tree = services!!.openTree(context, tree!!)
                    val hex = services!!.files(tree).hexPreview(item.uri(), 4096)
                    if (active.get()) ui.update { it.copy(status = "", hexDialog = item.name() to hex) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "读取十六进制失败" else "Hex read failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun mediaCollectionsReport(context: Context, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在读取媒体集合…" else "Reading media collections…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val buckets = LinkedHashMap<String, MutableList<String>>()
                    val counts = LinkedHashMap<String, Int>()
                    fun add(bucket: String, name: String, size: Long) {
                        val list = buckets.getOrPut(bucket) { ArrayList() }
                        if (list.size < 10) list.add(name + " · " + (size / 1024) + " KiB")
                        counts[bucket] = (counts[bucket] ?: 0) + 1
                    }
                    val resolver = context.contentResolver
                    val filesUri = android.provider.MediaStore.Files.getContentUri("external")
                    val projection = arrayOf(
                        android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME,
                        android.provider.MediaStore.Files.FileColumns.SIZE,
                        android.provider.MediaStore.Files.FileColumns.MIME_TYPE
                    )
                    resolver.query(filesUri, projection, null, null, android.provider.MediaStore.Files.FileColumns.DATE_MODIFIED + " DESC")?.use { cursor ->
                        val nameIdx = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.SIZE)
                        val mimeIdx = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.MIME_TYPE)
                        var scanned = 0
                        while (cursor.moveToNext() && scanned < 5000) {
                            scanned++
                            val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "" else ""
                            val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                            val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                            val lower = name.lowercase(Locale.ROOT)
                            val bucket = when {
                                mime.startsWith("image/") -> "images"
                                mime.startsWith("video/") -> "videos"
                                mime.startsWith("audio/") -> "audio"
                                mime == "application/vnd.android.package-archive" || lower.endsWith(".apk") -> "apks"
                                mime.startsWith("text/") || mime.contains("pdf") || mime.contains("word") || mime.contains("sheet") ||
                                    mime.contains("presentation") || lower.endsWith(".doc") || lower.endsWith(".xls") || lower.endsWith(".ppt") -> "documents"
                                else -> "other"
                            }
                            add(bucket, name, size)
                        }
                    }
                    runCatching {
                        val downloadsUri = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
                        resolver.query(downloadsUri, arrayOf(android.provider.MediaStore.Downloads.DISPLAY_NAME, android.provider.MediaStore.Downloads.SIZE), null, null,
                            android.provider.MediaStore.Downloads.DATE_MODIFIED + " DESC")?.use { cursor ->
                            val nameIdx = cursor.getColumnIndex(android.provider.MediaStore.Downloads.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(android.provider.MediaStore.Downloads.SIZE)
                            var scanned = 0
                            while (cursor.moveToNext() && scanned < 5000) {
                                scanned++
                                add("downloads", if (nameIdx >= 0) cursor.getString(nameIdx) ?: "" else "",
                                    if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L)
                            }
                        }
                    }
                    val labels = listOf("images" to (if (zh) "图片" else "Images"), "videos" to (if (zh) "视频" else "Videos"),
                        "audio" to (if (zh) "音频" else "Audio"), "downloads" to (if (zh) "下载" else "Downloads"),
                        "documents" to (if (zh) "文档" else "Documents"), "apks" to (if (zh) "安装包" else "APKs"),
                        "other" to (if (zh) "其他" else "Other"))
                    val out = StringBuilder()
                    out.append(if (zh) "媒体集合（MediaStore，最多扫描 5000 项）\n" else "Media collections (MediaStore, up to 5000 items)\n")
                    for ((key, label) in labels) {
                        out.append(label).append(": ").append(counts[key] ?: 0).append("\n")
                        for (sample in buckets[key].orEmpty()) out.append("  ").append(sample).append("\n")
                    }
                    if (active.get()) ui.update { it.copy(status = "", reportDialog = (if (zh) "媒体集合" else "Media collections") to out.toString()) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "读取媒体集合失败" else "Media collections failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun analyzeDirectory(context: Context, item: YHostedDocumentTree.Item?, duplicates: Boolean, cleanup: Boolean, zh: Boolean) {
        val treeUri = tree ?: return
        val parent = path.lastOrNull()
        if (item == null && parent == null) return
        ui.update { it.copy(status = if (zh) "正在分析目录…" else "Analyzing folder…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val tree = services!!.openTree(context, treeUri)
                    val rootUri = item?.uri() ?: parent!!
                    val rootName = if (item == null) DocumentsContract.getDocumentId(rootUri) else item.name()
                    val rootDirectory = item == null || item.directory()
                    val files = ArrayList<YHostedDocumentTree.Item>()
                    val dirs = intArrayOf(0)
                    val totalBytes = longArrayOf(0)
                    val visited = HashSet<String>()
                    fun walk(current: YHostedDocumentTree.Item, depth: Int) {
                        if (!active.get() || Thread.currentThread().isInterrupted || depth > 32 || files.size > 8000 || dirs[0] > 4000) return
                        if (!current.directory()) {
                            files.add(current)
                            totalBytes[0] += maxOf(0L, current.bytes())
                            return
                        }
                        if (!visited.add(documentKey(current.uri()))) return
                        dirs[0]++
                        try {
                            for (child in tree.list(current.uri())) walk(child, depth + 1)
                        } catch (_: Exception) { }
                    }
                    if (rootDirectory) {
                        dirs[0]++
                        for (child in tree.list(rootUri)) walk(child, 1)
                    } else files.add(item)
                    val largest = files.sortedByDescending { it.bytes() }.take(8)
                    val groups = LinkedHashMap<Long, MutableList<YHostedDocumentTree.Item>>()
                    if (duplicates || cleanup) {
                        for (file in files) {
                            if (file.bytes() <= 0) continue
                            groups.getOrPut(file.bytes()) { ArrayList() }.add(file)
                        }
                    }
                    val duplicateGroups = ArrayList<List<YHostedDocumentTree.Item>>()
                    var wasted = 0L
                    var hashed = 0
                    if (duplicates || cleanup) {
                        for (group in groups.values) {
                            if (group.size < 2) continue
                            if (hashed + group.size > 1200) break
                            val byHash = LinkedHashMap<String, MutableList<YHostedDocumentTree.Item>>()
                            for (file in group) {
                                hashed++
                                try {
                                    byHash.getOrPut(sha256(tree, file.uri())) { ArrayList() }.add(file)
                                } catch (_: Exception) { }
                            }
                            for (same in byHash.values) {
                                if (same.size < 2) continue
                                duplicateGroups.add(same)
                                wasted += (same.size - 1).toLong() * maxOf(0L, same[0].bytes())
                            }
                        }
                    }
                    val out = StringBuilder()
                    if (!duplicates) {
                        out.append(if (zh) "目录：" else "Folder: ").append(rootName).append("\n")
                        out.append(if (zh) "文件：" else "Files: ").append(files.size).append(" · ")
                            .append(if (zh) "子目录：" else "Folders: ").append(maxOf(0, dirs[0] - 1)).append("\n")
                        out.append(if (zh) "总大小：" else "Total size: ").append(totalBytes[0]).append(" B (")
                            .append(String.format(Locale.ROOT, "%.2f MiB", totalBytes[0] / 1048576.0)).append(")\n")
                        out.append(if (zh) "最大文件：" else "Largest files:\n")
                        for (file in largest) out.append("  ").append(file.name()).append(" · ").append(file.bytes()).append(" B\n")
                        if (cleanup) {
                            val now = System.currentTimeMillis()
                            val oldCutoff = now - 90L * 86400000L
                            val downloadCutoff = now - 30L * 86400000L
                            fun pathOf(file: YHostedDocumentTree.Item): String =
                                runCatching { DocumentsContract.getDocumentId(file.uri()) }.getOrDefault("").lowercase(Locale.ROOT)
                            val empty = files.filter { it.bytes() == 0L }
                            val temp = files.filter {
                                val n = it.name().lowercase(Locale.ROOT)
                                n.endsWith(".tmp") || n.endsWith(".log") || n.endsWith(".bak") || n.startsWith(".yfiles-")
                            }
                            val large = files.filter { it.bytes() >= 100L * 1024 * 1024 }
                            val oldFiles = files.filter { it.modified() > 0 && it.modified() < oldCutoff }
                            val oldDownloads = files.filter { pathOf(it).contains("download") && it.modified() > 0 && it.modified() < downloadCutoff }
                            val screenshots = files.filter { pathOf(it).contains("screenshot") }
                            val recordings = files.filter { pathOf(it).contains("record") }
                            val hidden = files.filter { it.name().startsWith(".") }
                            val apks = files.filter { it.name().lowercase(Locale.ROOT).endsWith(".apk") }
                            out.append(if (zh) "空文件：" else "Empty files: ").append(empty.size).append(" · ")
                                .append(if (zh) "临时/日志：" else "Temp/log: ").append(temp.size).append(" · ")
                                .append(if (zh) "大文件(≥100MB)：" else "Large (≥100MB): ").append(large.size).append(" · ")
                                .append(if (zh) "旧文件(>90天)：" else "Old (>90d): ").append(oldFiles.size).append("\n")
                            out.append(if (zh) "旧下载(>30天)：" else "Old downloads (>30d): ").append(oldDownloads.size).append(" · ")
                                .append(if (zh) "截图：" else "Screenshots: ").append(screenshots.size).append(" · ")
                                .append(if (zh) "录屏：" else "Recordings: ").append(recordings.size).append(" · ")
                                .append(if (zh) "隐藏文件：" else "Hidden: ").append(hidden.size).append(" · ")
                                .append(if (zh) "安装包：" else "APKs: ").append(apks.size).append("\n")
                            fun appendSample(label: String, list: List<YHostedDocumentTree.Item>) {
                                if (list.isNotEmpty()) out.append("  ").append(label).append(": ")
                                    .append(list.take(8).joinToString(", ") { it.name() }).append("\n")
                            }
                            appendSample(if (zh) "空文件" else "Empty", empty)
                            appendSample(if (zh) "临时" else "Temp", temp)
                            appendSample(if (zh) "大文件" else "Large", large)
                            appendSample(if (zh) "旧下载" else "Old downloads", oldDownloads)
                            appendSample(if (zh) "截图" else "Screenshots", screenshots)
                            appendSample(if (zh) "录屏" else "Recordings", recordings)
                        }
                    }
                    if (duplicates || cleanup) {
                        out.append(if (zh) "重复组：" else "Duplicate groups: ").append(duplicateGroups.size)
                            .append(" · ").append(if (zh) "可释放：" else "Reclaimable: ").append(wasted).append(" B (")
                            .append(String.format(Locale.ROOT, "%.2f MiB", wasted / 1048576.0)).append(")\n")
                        var shown = 0
                        for (same in duplicateGroups) {
                            if (shown++ >= 12) break
                            out.append("  [").append(same[0].bytes()).append(" B] ").append(same.joinToString(", ") { it.name() }).append("\n")
                        }
                    }
                    val report = out.toString()
                    if (active.get()) {
                        val title = if (duplicates) (if (zh) "重复文件检测" else "Duplicate files")
                        else if (cleanup) (if (zh) "清理报告" else "Cleanup report")
                        else (if (zh) "目录分析" else "Folder analysis")
                        ui.update { it.copy(status = "", reportDialog = title to report) }
                    }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "目录分析失败" else "Folder analysis failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun rootPathForUri(uri: Uri): String? {
        val id = try { DocumentsContract.getDocumentId(uri) } catch (_: Exception) { return null }
        if (id.startsWith("raw:")) return id.removePrefix("raw:")
        if (id.startsWith("primary:")) return "/storage/emulated/0/" + id.removePrefix("primary:")
        if (id.startsWith("home:")) return "/storage/emulated/0/Documents/" + id.removePrefix("home:")
        val colon = id.indexOf(':')
        if (colon > 0 && colon < id.length - 1) return "/storage/" + id.substring(0, colon) + "/" + id.substring(colon + 1)
        return null
    }


    private fun chmodItem(context: Context, item: YHostedDocumentTree.Item, mode: String, zh: Boolean) {
        if (!Regex("[0-7]{3,4}").matches(mode)) {
            ui.update { it.copy(status = if (zh) "权限模式无效（例如 644 / 755）" else "Invalid mode (e.g. 644 / 755)") }
            return
        }
        val path = rootPathForUri(item.uri())
        if (path == null) {
            ui.update { it.copy(status = if (zh) "无法从文档 URI 解析本地路径" else "Cannot map document URI to a local path") }
            return
        }
        val svc = services ?: return
        if (!svc.capabilityGranted("root") || svc.permissions().root() != "authorized") {
            ui.update { it.copy(status = if (zh) "请先在 YPlugs 授权 Root" else "Authorize Root in YPlugs first") }
            return
        }
        ui.update { it.copy(status = if (zh) "正在修改权限…" else "Applying chmod…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val result = svc.runRoot("chmod " + mode + " " + shellQuote(path), 6, 16 * 1024, false)
                    val ok = result.ok() && result.output().isBlank()
                    if (active.get()) ui.update { it.copy(status = if (ok) (if (zh) "已修改权限 $mode：$path" else "chmod $mode applied: $path")
                        else (if (zh) "chmod 失败：" else "chmod failed: ") + result.output().take(300)) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "chmod 失败" else "chmod failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun renameCandidate(name: String, prefix: String, suffix: String, numbering: Boolean, index: Int,
                                find: String, replace: String, regex: Boolean): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        if (numbering) return prefix + index + suffix + ext
        val transformed = if (find.isEmpty()) base else if (regex) Regex(find).replace(base, replace) else base.replace(find, replace)
        return prefix + transformed + suffix + ext
    }

    private fun batchRename(context: Context, parent: Uri, prefix: String, suffix: String, numbering: Boolean,
                            find: String, replace: String, regex: Boolean, zh: Boolean) {
        val treeUri = tree ?: return
        ui.update { it.copy(status = if (zh) "正在批量重命名…" else "Batch renaming…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val tree = services!!.openTree(context, treeUri)
                    val items = tree.list(parent).filter { !it.directory() && it.supports(DocumentsContract.Document.FLAG_SUPPORTS_RENAME) }
                    val used = HashSet<String>()
                    for (entry in tree.list(parent)) used.add(entry.name())
                    var renamed = 0
                    var index = 1
                    for (item in items) {
                        val name = item.name()
                        val candidate = try {
                            renameCandidate(name, prefix, suffix, numbering, index, find, replace, regex)
                        } catch (_: Exception) {
                            throw IllegalArgumentException("invalid rename pattern")
                        }
                        if (candidate == name || candidate.isEmpty() || candidate.length > 240 || candidate.contains('/') || candidate.contains('\\')) continue
                        if (numbering) index++
                        if (used.contains(candidate)) continue
                        tree.rename(item, candidate)
                        used.remove(name)
                        used.add(candidate)
                        renamed++
                    }
                    if (active.get()) ui.update { it.copy(status = if (zh) "已重命名 $renamed 个文件" else "Renamed $renamed files") }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "批量重命名失败" else "Batch rename failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun load(zh: Boolean) {
        val serial = generation.incrementAndGet()
        val selected = tree
        if (selected == null) {
            ui.update { it.copy(status = if (zh) "请选择文件夹" else "Choose a folder") }
            return
        }
        val doc = path.lastOrNull()
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val fs = services!!.openTree(application!!, selected)
                    val current = doc ?: fs.root()
                    val items = fs.list(current)
                    if (active.get() && generation.get() == serial) {
                        val depth: Int
                        synchronized(path) {
                            if (path.isEmpty()) path.addLast(current)
                            depth = path.size
                        }
                        ui.update {
                            it.copy(
                                rows = items,
                                documentId = DocumentsContract.getDocumentId(current),
                                pathDepth = depth,
                                treeSelected = true,
                                status = DocumentsContract.getDocumentId(current) + " · " + items.size,
                                pending = pending
                            )
                        }
                    }
                } catch (_: Exception) {
                    if (generation.get() == serial) ui.update { it.copy(rows = emptyList(), status = if (zh) "文件夹不可用，请重新授权" else "Folder unavailable; select it again") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun openLocation(chosen: Uri, folders: List<Uri>, zh: Boolean) {
        tree = chosen
        synchronized(path) {
            path.clear()
            path.addAll(folders)
        }
        ui.update { it.copy(rows = emptyList(), treeSelected = true, pathDepth = folders.size, pending = pending) }
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val old = store.refresh()
                    if (store.patch(old.revision(), mapOf("tree" to chosen.toString())) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    load(zh)
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "保存文件夹失败" else "Could not save folder") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun openTree(chosen: Uri, zh: Boolean) = openLocation(chosen, emptyList(), zh)

    private fun navigateTo(item: YHostedDocumentTree.Item, zh: Boolean) {
        synchronized(path) { path.addLast(item.uri()) }
        load(zh)
    }

    private fun goUp(zh: Boolean) {
        var canGo = false
        synchronized(path) {
            if (path.size > 1) { path.removeLast(); canGo = true }
        }
        if (canGo) load(zh)
    }

    private fun mutate(zh: Boolean, action: (YHostedDocumentTree) -> Unit) {
        val selected = tree ?: return
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    action(services!!.openTree(application!!, selected))
                    load(zh)
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "操作失败，检查文件夹写入授权" else "Operation failed; check write grant") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun createFile(context: Context, parent: Uri, name: String, zh: Boolean) {
        val treeUri = tree ?: return
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    services!!.openTree(context, treeUri).root()
                    val resolver = context.contentResolver
                    if (resolver.persistedUriPermissions.none { treeUri == it.uri && it.isWritePermission }) throw IOException("no write grant")
                    val mime = mimeForName(name)
                    val doc = DocumentsContract.createDocument(resolver, parent, mime, name) ?: throw IOException("create failed")
                    resolver.openOutputStream(doc, "w")?.use { it.write(ByteArray(0)) }
                    if (active.get()) {
                        ui.update { it.copy(status = if (zh) "已创建：$name" else "Created: $name") }
                        load(zh)
                    }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "创建文件失败" else "Could not create file") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun paste(keepBoth: Boolean, replacement: YHostedDocumentTree.Item?, zh: Boolean) {
        val transfer = pending ?: return
        val destination: Uri
        synchronized(path) { destination = path.lastOrNull() ?: return }
        val destinationTree = tree ?: return
        val sameTree = transfer.tree == destinationTree
        if (transfer.item.directory() && path.contains(transfer.item.uri())) {
            ui.update { it.copy(status = if (zh) "目标不能是源文件夹的子目录" else "Choose a destination outside the source folder") }
            return
        }
        if (transfer.move && transfer.parent == destination) return
        val scope = worker ?: return
        val app = application ?: return
        try {
            scope.submit {
                try {
                    val sourceTree = services!!.openTree(app, transfer.tree)
                    val targetTree = services!!.openTree(app, destinationTree)
                    val resolver = app.contentResolver
                    val item = currentItem(sourceTree, transfer.parent, transfer.item.uri())
                    val occupied = HashSet<String>()
                    val destinationItems = targetTree.list(destination)
                    for (entry in destinationItems) occupied.add(entry.name())
                    val matches = destinationItems.filter { item.name() == it.name() }
                    val conflict = matches.isNotEmpty()
                    val replaceable = if (matches.size == 1) matches[0] else null
                    val canReplace = replaceable != null && !item.directory() && !replaceable.directory() &&
                        documentKey(item.uri()) != documentKey(replaceable.uri()) &&
                        replaceable.supports(DocumentsContract.Document.FLAG_SUPPORTS_RENAME) &&
                        replaceable.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE)
                    if (replacement != null && (!canReplace || replacement != replaceable)) throw IOException("Replacement target changed")
                    if (conflict && !keepBoth && replacement == null) {
                        if (active.get()) {
                            ui.update { it.copy(conflict = Conflict(item.name(), if (canReplace) replaceable else null), pending = transfer) }
                        }
                        return@submit null
                    }
                    val destinationName = if (conflict) keepBothName(item.name(), item.uri(), destination, occupied) else item.name()
                    var result: Uri? = if (replacement == null) null else replaceFile(app, targetTree, destination, item, replacement)
                    if (result != null && transfer.move) {
                        if (!active.get() || item != currentItem(sourceTree, transfer.parent, item.uri())) throw IOException("Replaced destination; source changed or transfer was stopped")
                        sourceTree.delete(item)
                    }
                    val flag = if (transfer.move) DocumentsContract.Document.FLAG_SUPPORTS_MOVE else DocumentsContract.Document.FLAG_SUPPORTS_COPY
                    if (!conflict && sameTree && item.supports(flag)) {
                        result = if (transfer.move) DocumentsContract.moveDocument(resolver, item.uri(), transfer.parent, destination)
                        else DocumentsContract.copyDocument(resolver, item.uri(), destination)
                    }
                    if (result == null) {
                        if (item.directory()) {
                            val directories = HashSet<String>()
                            val before = snapshot(sourceTree, item, directories, 0, intArrayOf(0))
                            if (directories.contains(documentKey(destination))) throw IOException("Destination is in the source directory")
                            result = copyDirectory(app, targetTree, before, destination, destinationName)
                            if (transfer.move && before != snapshot(sourceTree, item, HashSet(), 0, intArrayOf(0))) {
                                throw IOException("Directory copied; source changed and was kept")
                            }
                        } else {
                            result = copyFile(app, item.uri(), destination, destinationName, item.mime())
                        }
                        if (transfer.move) {
                            if (!active.get() || item != currentItem(sourceTree, transfer.parent, item.uri())) throw IOException("Copied; source changed or transfer was stopped")
                            sourceTree.delete(item)
                        }
                    }
                    if (result == null) throw IOException("Document provider refused transfer")
                    if (active.get()) {
                        if (pending == transfer) pending = null
                        ui.update { it.copy(pending = null, conflict = null, confirmReplace = false) }
                        load(zh)
                    }
                } catch (e: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "复制或移动失败" else "Copy or move failed") + " - " + e.message) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun bytesHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) out.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
        return out.toString()
    }

    private fun stageFile(context: Context, uri: Uri, name: String, maxBytes: Long = 512L * 1024 * 1024): File {
        val dir = File(context.cacheDir, "yfiles-stage").apply { mkdirs() }
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "file" }
        val target = File(dir, System.nanoTime().toString() + "-" + safe)
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("stream unavailable")
        var total = 0L
        input.use { source ->
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("cancelled")
                    val count = source.read(buffer)
                    if (count == -1) break
                    total += count
                    if (total > maxBytes) throw IOException("file exceeds stage limit")
                    out.write(buffer, 0, count)
                }
            }
        }
        return target
    }

    private fun renderPdfPage(file: File, index: Int): PdfPreview {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                val pages = renderer.pageCount
                if (pages <= 0) throw IOException("PDF has no pages")
                val safeIndex = index.coerceIn(0, pages - 1)
                renderer.openPage(safeIndex).use { page ->
                    val width = 1080
                    val height = (width.toLong() * page.height / page.width.coerceAtLeast(1)).toInt().coerceIn(64, 4096)
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return PdfPreview(file.name, file, safeIndex, pages, bitmap)
                }
            }
        }
    }

    private fun openPdfPreview(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在渲染 PDF…" else "Rendering PDF…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val staged = stageFile(context, item.uri(), item.name(), 256L * 1024 * 1024)
                    val preview = renderPdfPage(staged, 0)
                    if (active.get()) ui.update { it.copy(status = (if (zh) "PDF 预览：" else "PDF preview: ") + preview.title, pdfPreview = preview) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "PDF 渲染失败" else "PDF render failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun stepPdfPreview(delta: Int, zh: Boolean) {
        val current = ui.value.pdfPreview ?: return
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val next = renderPdfPage(current.file, current.page + delta)
                    if (active.get()) ui.update { it.copy(pdfPreview = next, status = (if (zh) "PDF 第 " else "PDF page ") + (next.page + 1) + "/" + next.pages) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "PDF 翻页失败" else "PDF page failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun showChecksums(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在计算全部校验和…" else "Computing checksums…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val algorithms = listOf("MD5", "SHA-1", "SHA-256", "SHA-512")
                    val digests = algorithms.map { MessageDigest.getInstance(it) }
                    val input = context.contentResolver.openInputStream(item.uri()) ?: throw IOException("stream unavailable")
                    input.use { source ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("cancelled")
                            val count = source.read(buffer)
                            if (count == -1) break
                            for (digest in digests) digest.update(buffer, 0, count)
                        }
                    }
                    val text = algorithms.indices.joinToString("\n") { algorithms[it] + "\n" + bytesHex(digests[it].digest()) }
                    if (active.get()) ui.update { it.copy(status = if (zh) "校验和计算完成" else "Checksums ready", shaDialog = (if (zh) "全部校验和 · " else "All checksums · ") + item.name() to text) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "校验和计算失败" else "Checksum failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun analyzeApk(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在分析 APK…" else "Analyzing APK…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val staged = stageFile(context, item.uri(), item.name(), 512L * 1024 * 1024)
                    val pm = context.packageManager
                    val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNATURES
                    val info = pm.getPackageArchiveInfo(staged.absolutePath, flags) ?: throw IOException("not a valid APK")
                    info.applicationInfo?.let { app -> app.sourceDir = staged.absolutePath; app.publicSourceDir = staged.absolutePath }
                    val out = StringBuilder()
                    out.append(if (zh) "包名：" else "Package: ").append(info.packageName).append('\n')
                    out.append(if (zh) "应用名：" else "Label: ").append(runCatching { pm.getApplicationLabel(info.applicationInfo!!).toString() }.getOrDefault("—")).append('\n')
                    out.append(if (zh) "版本：" else "Version: ").append(info.versionName ?: "—").append(" (").append(info.longVersionCode).append(")\n")
                    out.append("minSdk=").append(info.applicationInfo?.minSdkVersion ?: 0).append(" targetSdk=").append(info.applicationInfo?.targetSdkVersion ?: 0).append('\n')
                    val permissions = info.requestedPermissions ?: emptyArray()
                    out.append(if (zh) "权限（" else "Permissions (").append(permissions.size).append("):\n")
                    for (permission in permissions.take(80)) out.append("  ").append(permission).append('\n')
                    val signatures = info.signatures ?: emptyArray()
                    out.append(if (zh) "签名者：" else "Signers: ").append(signatures.size).append('\n')
                    for (signature in signatures.take(4)) {
                        val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                        out.append("  SHA-256 ").append(bytesHex(digest)).append('\n')
                    }
                    ZipFile(staged).use { zip ->
                        val dexEntries = zip.entries().asSequence().filter { it.name.matches(Regex("classes\\d*\\.dex")) }.toList()
                        val libs = zip.entries().asSequence().filter { it.name.startsWith("lib/") && it.name.endsWith(".so") }.map { it.name }.toList()
                        out.append("DEX files: ").append(dexEntries.size).append('\n')
                        var totalMethods = 0L
                        for (entry in dexEntries) {
                            val count = runCatching {
                                zip.getInputStream(entry).use { input ->
                                    val header = ByteArray(112)
                                    var read = 0
                                    while (read < header.size) {
                                        val n = input.read(header, read, header.size - read)
                                        if (n <= 0) break
                                        read += n
                                    }
                                    if (read >= 92 && header[0] == 'd'.code.toByte() && header[1] == 'e'.code.toByte() &&
                                        header[2] == 'x'.code.toByte() && header[3] == 10.toByte()) {
                                        ByteBuffer.wrap(header, 88, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                                    } else 0L
                                }
                            }.getOrDefault(0L)
                            totalMethods += count
                            out.append("  ").append(entry.name).append(": ").append(count).append(" methods\n")
                        }
                        out.append(if (zh) "DEX 方法总数：" else "Total DEX methods: ").append(totalMethods)
                            .append(" / 65536\n")
                        out.append(if (zh) "原生库（" else "Native libs (").append(libs.size).append("):\n")
                        for (lib in libs.take(40)) out.append("  ").append(lib).append('\n')
                    }
                    if (active.get()) ui.update { it.copy(status = if (zh) "APK 分析完成" else "APK analyzed", reportDialog = (if (zh) "APK 分析 · " else "APK Analyzer · ") + item.name() to out.toString()) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "APK 分析失败" else "APK analysis failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun parseTar(file: File, maxEntries: Int = 4000): List<TarRow> {
        val rows = ArrayList<TarRow>()
        val input = FileInputStream(file)
        input.use { stream ->
            val header = ByteArray(512)
            var offset = 0L
            var pendingLongName: String? = null
            while (true) {
                if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("cancelled")
                var read = 0
                while (read < 512) {
                    val count = stream.read(header, read, 512 - read)
                    if (count == -1) break
                    read += count
                }
                if (read == 0) break
                if (read < 512) throw IOException("truncated tar header")
                var zero = true
                for (b in header) if (b.toInt() != 0) { zero = false; break }
                if (zero) break
                val rawName = String(header, 0, 100, StandardCharsets.UTF_8).trimEnd('\u0000', ' ')
                val prefix = String(header, 345, 155, StandardCharsets.UTF_8).trimEnd('\u0000', ' ')
                var name = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                val sizeText = String(header, 124, 12, StandardCharsets.UTF_8).trim('\u0000', ' ')
                val size = if (sizeText.isEmpty()) 0L else sizeText.trim().toLongOrNull(8) ?: 0L
                val type = header[156].toInt().toChar()
                val dataOffset = offset + 512
                offset = dataOffset + ((size + 511) / 512) * 512
                if (type == 'L') {
                    val buf = ByteArray(size.toInt().coerceIn(0, 4096))
                    var got = 0
                    while (got < buf.size) { val c = stream.read(buf, got, buf.size - got); if (c == -1) break; got += c }
                    pendingLongName = String(buf, 0, got, StandardCharsets.UTF_8).trimEnd('\u0000')
                    stream.skip(offset - (dataOffset + got))
                    continue
                }
                if (pendingLongName != null) { name = pendingLongName; pendingLongName = null }
                if (type == 'x' || type == 'g' || type == 'K') { stream.skip(offset - dataOffset); continue }
                val directory = type == '5' || name.endsWith("/")
                val clean = name.trimStart('/').trimEnd('/')
                if (clean.isNotEmpty() && clean.length <= 4096) {
                    rows.add(TarRow(clean, clean.substringAfterLast('/'), directory, size, dataOffset))
                    if (rows.size >= maxEntries) break
                }
                stream.skip(offset - dataOffset)
            }
        }
        return rows
    }

    private fun openTarArchive(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在读取归档…" else "Reading archive…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val lower = item.name().lowercase(Locale.ROOT)
                    val gzip = lower.endsWith(".gz") || lower.endsWith(".tgz")
                    var staged = stageFile(context, item.uri(), item.name(), 512L * 1024 * 1024)
                    if (gzip) {
                        val unpacked = File(staged.parentFile, staged.name + ".tar")
                        GZIPInputStream(FileInputStream(staged)).use { source ->
                            FileOutputStream(unpacked).use { out ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = source.read(buffer)
                                    if (count == -1) break
                                    out.write(buffer, 0, count)
                                }
                            }
                        }
                        staged.delete()
                        staged = unpacked
                    }
                    val rows = parseTar(staged)
                    if (active.get()) ui.update { it.copy(status = (if (zh) "归档条目：" else "Archive entries: ") + rows.size, tar = TarState(item.name(), rows)) }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "读取归档失败（仅支持 TAR/GZIP）" else "Archive read failed (TAR/GZIP only)") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun extractTar(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        val treeUri = tree ?: return
        val parent = path.lastOrNull() ?: return
        ui.update { it.copy(status = if (zh) "正在解压 TAR…" else "Extracting TAR…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val lower = item.name().lowercase(Locale.ROOT)
                    val gzip = lower.endsWith(".gz") || lower.endsWith(".tgz")
                    var staged = stageFile(context, item.uri(), item.name(), 512L * 1024 * 1024)
                    if (gzip) {
                        val unpacked = File(staged.parentFile, staged.name + ".tar")
                        GZIPInputStream(FileInputStream(staged)).use { source ->
                            FileOutputStream(unpacked).use { out -> source.copyTo(out, 64 * 1024) }
                        }
                        staged.delete()
                        staged = unpacked
                    }
                    val rows = parseTar(staged)
                    val rootName = item.name().replace(Regex("(?i)\\.(tar\\.gz|tgz|tar)$"), "").ifBlank { "archive" }
                    val tree = services!!.openTree(context, treeUri)
                    val base = tree.createDirectory(parent, rootName.take(120))
                    val dirs = HashMap<String, Uri>()
                    dirs[""] = base
                    FileInputStream(staged).use { stream ->
                        for (row in rows) {
                            if (!active.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("cancelled")
                            val segments = row.path.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
                            if (segments.isEmpty()) continue
                            var current = base
                            var prefix = ""
                            for (i in 0 until segments.size - 1) {
                                prefix = if (prefix.isEmpty()) segments[i] else prefix + "/" + segments[i]
                                current = dirs[prefix] ?: tree.createDirectory(current, segments[i].take(200)).also { dirs[prefix] = it }
                            }
                            val fileName = segments.last()
                            if (row.directory) {
                                val dirPath = if (prefix.isEmpty()) fileName else "$prefix/$fileName"
                                if (!dirs.containsKey(dirPath)) dirs[dirPath] = tree.createDirectory(current, fileName.take(200))
                            } else {
                                val outUri = DocumentsContract.createDocument(context.contentResolver, current, mimeForName(fileName), fileName) ?: throw IOException("create failed")
                                context.contentResolver.openOutputStream(outUri, "w")?.use { out ->
                                    val remaining = row.size
                                    stream.skip(row.offset - stream.channel.position())
                                    var left = remaining
                                    val buffer = ByteArray(64 * 1024)
                                    while (left > 0) {
                                        val count = stream.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                                        if (count == -1) break
                                        out.write(buffer, 0, count)
                                        left -= count
                                    }
                                }
                            }
                        }
                    }
                    if (active.get()) {
                        ui.update { it.copy(status = if (zh) "TAR 已解压" else "TAR extracted") }
                        load(zh)
                    }
                } catch (_: Exception) {
                    if (active.get()) ui.update { it.copy(status = if (zh) "解压 TAR 失败" else "TAR extraction failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun updateIntegrity(key: String, digest: String?, zh: Boolean, message: String) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    val map = runCatching { JSONObject(current.values().text("integrity", "{}")) }.getOrDefault(JSONObject())
                    if (digest == null) map.remove(key) else map.put(key, digest)
                    val encoded = map.toString()
                    if (encoded.length > 64 * 1024) throw IllegalStateException("integrity store too large")
                    if (store.patch(current.revision(), mapOf("integrity" to encoded)) == YConfigStore.Result.STALE) throw IllegalStateException("busy")
                    ui.update { it.copy(status = message) }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "完整性记录保存失败" else "Integrity save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun watchIntegrity(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        val scope = worker ?: return
        val treeUri = tree ?: return
        ui.update { it.copy(status = if (zh) "正在记录完整性基线…" else "Recording integrity baseline…") }
        try {
            scope.submit {
                try {
                    val digest = sha256(services!!.openTree(context, treeUri), item.uri())
                    if (active.get()) updateIntegrity(item.uri().toString(), digest, zh, (if (zh) "已记录完整性基线：" else "Integrity baseline saved: ") + item.name())
                } catch (_: Exception) { if (active.get()) ui.update { it.copy(status = if (zh) "记录基线失败" else "Baseline failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun scanIntegrity(context: Context, zh: Boolean) {
        val scope = worker ?: return
        val treeUri = tree ?: return
        ui.update { it.copy(status = if (zh) "正在校验完整性…" else "Scanning integrity…") }
        try {
            scope.submit {
                try {
                    val map = runCatching { JSONObject(config?.snapshot()?.values()?.text("integrity", "{}") ?: "{}") }.getOrDefault(JSONObject())
                    val tree = services!!.openTree(context, treeUri)
                    val out = StringBuilder()
                    var unchanged = 0
                    var changed = 0
                    var missing = 0
                    var checked = 0
                    for (item in ui.value.rows) {
                        if (item.directory()) continue
                        val key = item.uri().toString()
                        val expected = map.optString(key, "")
                        if (expected.isEmpty()) continue
                        checked++
                        try {
                            val actual = sha256(tree, item.uri())
                            if (actual == expected) { unchanged++; out.append("[UNCHANGED] ").append(item.name()).append(10.toChar()) }
                            else { changed++; out.append("[CHANGED] ").append(item.name()).append(10.toChar()).append("  expected=").append(expected.take(16)).append(" actual=").append(actual.take(16)).append(10.toChar()) }
                        } catch (_: Exception) { missing++; out.append("[UNREADABLE] ").append(item.name()).append(10.toChar()) }
                    }
                    if (checked == 0) out.append(if (zh) "当前目录没有已记录的完整性基线。" else "No integrity baselines in this folder.")
                    else out.insert(0, (if (zh) "已检查 $checked · 未变 $unchanged · 已变 $changed · 缺失/不可读 $missing\n" else "Checked $checked · unchanged $unchanged · changed $changed · missing/unreadable $missing\n"))
                    if (active.get()) ui.update { it.copy(status = (if (zh) "完整性扫描完成，已检查 " else "Integrity scan checked ") + checked, reportDialog = (if (zh) "完整性扫描" else "Integrity scan") to out.toString()) }
                } catch (_: Exception) { if (active.get()) ui.update { it.copy(status = if (zh) "完整性扫描失败" else "Integrity scan failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun deriveKey(password: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, 100_000, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }

    private fun encryptFile(context: Context, item: YHostedDocumentTree.Item, password: String, zh: Boolean) {
        if (password.length < 6) { ui.update { it.copy(status = if (zh) "密码至少 6 位" else "Password must be at least 6 characters") }; return }
        val treeUri = tree ?: return
        val parent = path.lastOrNull() ?: return
        val scope = worker ?: return
        ui.update { it.copy(status = if (zh) "正在加密文件…" else "Encrypting…") }
        try {
            scope.submit {
                try {
                    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                    val key = deriveKey(password.toCharArray(), salt)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
                    val tree = services!!.openTree(context, treeUri)
                    val name = item.name().take(200) + ".yenc"
                    val outUri = DocumentsContract.createDocument(context.contentResolver, parent, "application/octet-stream", name) ?: throw IOException("create failed")
                    val input = context.contentResolver.openInputStream(item.uri()) ?: throw IOException("input unavailable")
                    context.contentResolver.openOutputStream(outUri, "w")?.use { raw ->
                        raw.write("YFENC1".toByteArray(StandardCharsets.US_ASCII))
                        raw.write(salt); raw.write(iv)
                        CipherOutputStream(raw, cipher).use { encrypted -> input.use { it.copyTo(encrypted, 64 * 1024) } }
                    } ?: throw IOException("output unavailable")
                    if (active.get()) { ui.update { it.copy(status = (if (zh) "已加密：" else "Encrypted: ") + name) }; load(zh) }
                } catch (_: Exception) { if (active.get()) ui.update { it.copy(status = if (zh) "加密失败" else "Encryption failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun decryptFile(context: Context, item: YHostedDocumentTree.Item, password: String, zh: Boolean) {
        val treeUri = tree ?: return
        val parent = path.lastOrNull() ?: return
        val scope = worker ?: return
        ui.update { it.copy(status = if (zh) "正在解密文件…" else "Decrypting…") }
        try {
            scope.submit {
                try {
                    val input = context.contentResolver.openInputStream(item.uri()) ?: throw IOException("input unavailable")
                    val magic = ByteArray(6)
                    if (input.read(magic) != 6 || String(magic, StandardCharsets.US_ASCII) != "YFENC1") throw IOException("not a YFiles encrypted file")
                    val salt = ByteArray(16).also { buf -> var got = 0; while (got < buf.size) { val c = input.read(buf, got, buf.size - got); if (c == -1) throw IOException("truncated"); got += c } }
                    val iv = ByteArray(12).also { buf -> var got = 0; while (got < buf.size) { val c = input.read(buf, got, buf.size - got); if (c == -1) throw IOException("truncated"); got += c } }
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, deriveKey(password.toCharArray(), salt), GCMParameterSpec(128, iv))
                    val outputName = item.name().removeSuffix(".yenc").ifBlank { "decrypted" }.take(200)
                    val outUri = DocumentsContract.createDocument(context.contentResolver, parent, mimeForName(outputName), outputName) ?: throw IOException("create failed")
                    context.contentResolver.openOutputStream(outUri, "w")?.use { out ->
                        CipherInputStream(input, cipher).use { decrypted -> decrypted.copyTo(out, 64 * 1024) }
                    } ?: throw IOException("output unavailable")
                    if (active.get()) { ui.update { it.copy(status = (if (zh) "已解密：" else "Decrypted: ") + outputName) }; load(zh) }
                } catch (_: Exception) { if (active.get()) ui.update { it.copy(status = if (zh) "解密失败（密码错误或文件损坏）" else "Decryption failed (wrong password or corrupted file)") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun secureDelete(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        val treeUri = tree ?: return
        val scope = worker ?: return
        ui.update { it.copy(status = if (zh) "正在尽力覆写并删除…" else "Overwriting and deleting…") }
        try {
            scope.submit {
                try {
                    val tree = services!!.openTree(context, treeUri)
                    val size = item.bytes().coerceAtLeast(0L)
                    if (size > 0 && size <= 128L * 1024 * 1024) {
                        runCatching {
                            context.contentResolver.openOutputStream(item.uri(), "rwt")?.use { out ->
                                val buffer = ByteArray(64 * 1024).also { SecureRandom().nextBytes(it) }
                                var left = size
                                while (left > 0) {
                                    val count = minOf(buffer.size.toLong(), left).toInt()
                                    out.write(buffer, 0, count)
                                    left -= count
                                }
                                out.flush()
                            }
                        }
                    }
                    tree.delete(item)
                    if (active.get()) { ui.update { it.copy(status = (if (zh) "已尽力覆写并删除：" else "Best-effort secure deleted: ") + item.name()) }; load(zh) }
                } catch (_: Exception) { if (active.get()) ui.update { it.copy(status = if (zh) "安全删除失败" else "Secure delete failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun note(message: String) {
        pluginHost.log("INFO", message)
        ui.update { it.copy(status = message) }
    }

    private fun patchConfigValues(changes: Map<String, Any>, zh: Boolean, message: String) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), changes) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yfiles", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    ui.update { it.copy(status = message) }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveRemoteLists(connections: List<RemoteConnection>, clouds: List<CloudAccount>, zh: Boolean, message: String) {
        ui.update { it.copy(remoteConnections = connections, cloudAccounts = clouds) }
        patchConfigValues(mapOf("connections" to RemoteConnection.encode(connections), "clouds" to CloudAccount.encode(clouds)), zh, message)
    }

    private fun addConnection(fields: Map<String, String>, zh: Boolean) {
        val protocol = fields["protocol"].orEmpty().trim().lowercase(Locale.ROOT).ifBlank { "webdav" }
        if (protocol !in listOf("webdav", "ftp", "smb", "sftp")) {
            ui.update { it.copy(status = if (zh) "协议需为 webdav/ftp/smb/sftp" else "Protocol must be webdav/ftp/smb/sftp") }
            return
        }
        val host = fields["host"].orEmpty().trim()
        if (host.isEmpty() || host.length > 512) {
            ui.update { it.copy(status = if (zh) "主机地址无效" else "Invalid host") }
            return
        }
        val port = fields["port"].orEmpty().trim().toIntOrNull() ?: RemoteConnection.defaultPort(protocol)
        if (port !in 1..65535) { ui.update { it.copy(status = if (zh) "端口无效" else "Invalid port") }; return }
        val name = fields["name"].orEmpty().trim().ifBlank { "$protocol · $host" }.take(80)
        val connection = RemoteConnection(
            UUID.randomUUID().toString(), name, protocol, host, port,
            fields["username"].orEmpty(), fields["password"].orEmpty(), fields["share"].orEmpty().trim(),
            fields["path"].orEmpty().trim(), fields["keyPath"].orEmpty().trim(), fields["passphrase"].orEmpty(),
            fields["tls"].orEmpty().trim().equals("true", true)
        )
        saveRemoteLists(ui.value.remoteConnections + connection, ui.value.cloudAccounts, zh, (if (zh) "已保存连接：" else "Connection saved: ") + name)
    }

    private fun deleteConnection(id: String, zh: Boolean) {
        saveRemoteLists(ui.value.remoteConnections.filter { it.id != id }, ui.value.cloudAccounts, zh, if (zh) "已删除连接" else "Connection deleted")
    }

    private fun addCloud(fields: Map<String, String>, zh: Boolean) {
        val provider = fields["provider"].orEmpty().trim().lowercase(Locale.ROOT).ifBlank { "google" }
        if (provider !in listOf("google", "dropbox", "onedrive")) {
            ui.update { it.copy(status = if (zh) "云盘需为 google/dropbox/onedrive" else "Provider must be google/dropbox/onedrive") }
            return
        }
        val token = fields["token"].orEmpty().trim()
        if (token.length < 8 || token.length > 4096) { ui.update { it.copy(status = if (zh) "OAuth 令牌无效" else "Invalid OAuth token") }; return }
        val name = fields["name"].orEmpty().trim().ifBlank { provider }.take(80)
        val account = CloudAccount(UUID.randomUUID().toString(), name, provider, token)
        saveRemoteLists(ui.value.remoteConnections, ui.value.cloudAccounts + account, zh, (if (zh) "已保存云盘：" else "Cloud account saved: ") + name)
    }

    private fun deleteCloud(id: String, zh: Boolean) {
        saveRemoteLists(ui.value.remoteConnections, ui.value.cloudAccounts.filter { it.id != id }, zh, if (zh) "已删除云盘账户" else "Cloud account deleted")
    }

    private fun browseRemote(connection: RemoteConnection, remotePath: String, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(status = (if (zh) "正在列出远程目录…" else "Listing remote folder…"), remoteTitle = connection.name, remotePath = remotePath, remoteCloud = false, remoteEntries = emptyList()) }
        try {
            scope.submit {
                try {
                    val entries = RemoteClient(svc, connection).list(remotePath)
                    if (active.get()) ui.update { it.copy(remoteEntries = entries, remotePath = remotePath, status = (if (zh) "远程条目：" else "Remote entries: ") + entries.size) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "远程浏览失败：" else "Remote browse failed: ") + error.javaClass.simpleName + " " + (error.message ?: "")) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun browseCloud(account: CloudAccount, folder: String, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(status = (if (zh) "正在列出云盘目录…" else "Listing cloud folder…"), remoteTitle = account.name, remotePath = folder, remoteCloud = true, remoteEntries = emptyList()) }
        try {
            scope.submit {
                try {
                    val entries = CloudClient(svc, account.provider, account.token).list(folder)
                    if (active.get()) ui.update { it.copy(remoteEntries = entries, remotePath = folder, status = (if (zh) "云盘条目：" else "Cloud entries: ") + entries.size) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "云盘浏览失败：" else "Cloud browse failed: ") + error.javaClass.simpleName + " " + (error.message ?: "")) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun downloadRemoteEntry(entry: RemoteEntry, cloud: Boolean, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        val treeUri = tree
        val parent = path.lastOrNull()
        if (treeUri == null || parent == null) {
            ui.update { it.copy(status = if (zh) "请先授权并打开一个本地文件夹" else "Open a granted local folder first") }
            return
        }
        val conn = ui.value.remoteConnections.firstOrNull { it.name == ui.value.remoteTitle }
        val account = ui.value.cloudAccounts.firstOrNull { it.name == ui.value.remoteTitle }
        if (!cloud && conn == null) { ui.update { it.copy(status = if (zh) "连接不存在" else "Connection missing") }; return }
        if (cloud && account == null) { ui.update { it.copy(status = if (zh) "云盘账户不存在" else "Cloud account missing") }; return }
        ui.update { it.copy(status = (if (zh) "正在下载到当前文件夹…" else "Downloading to current folder…") + " " + entry.name) }
        try {
            scope.submit {
                try {
                    val bytes = if (cloud) CloudClient(svc, account!!.provider, account.token).get(entry.path)
                    else RemoteClient(svc, conn!!).get(entry.path)
                    val name = entry.name.replace(Regex("[/\\\\]"), "_").take(200).ifBlank { "download.bin" }
                    val resolver = application!!.contentResolver
                    val doc = DocumentsContract.createDocument(resolver, parent, entry.name.let { mimeForName(it) }, name) ?: throw IOException("create failed")
                    resolver.openOutputStream(doc, "w")?.use { it.write(bytes) }
                    if (active.get()) {
                        ui.update { it.copy(status = (if (zh) "已下载：" else "Downloaded: ") + name + " (" + bytes.size + " B)") }
                        load(zh)
                    }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "下载失败：" else "Download failed: ") + error.javaClass.simpleName + " " + (error.message ?: "")) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun remoteParent(connection: RemoteConnection, current: String): String {
        if (connection.protocol == "webdav" && (current.startsWith("http://") || current.startsWith("https://"))) {
            val base = connection.host.trimEnd('/')
            if (current.trimEnd('/') == base) return current
            val index = current.trimEnd('/').lastIndexOf('/')
            val parent = if (index > current.indexOf("://") + 2) current.substring(0, index) else base
            return if (parent.length < base.length) base else parent
        }
        val trimmed = current.trimEnd('/')
        if (trimmed.isEmpty() || trimmed == "/") return current
        val index = trimmed.lastIndexOf('/')
        val parent = if (index <= 0) "/" else trimmed.substring(0, index)
        return if (parent == trimmed) current else parent
    }

    private fun localShareAddresses(): String {
        val out = ArrayList<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress) out.add(address.hostAddress ?: continue)
                }
            }
        } catch (_: Exception) { }
        if (out.isEmpty()) out.add("127.0.0.1")
        return out.joinToString(", ")
    }

    private fun startShare(context: Context, http: Boolean, ftp: Boolean, allowLan: Boolean, httpPort: Int, ftpPort: Int, zh: Boolean) {
        val treeUri = tree
        val parent = path.lastOrNull()
        val svc = services
        if (treeUri == null || parent == null || svc == null) {
            ui.update { it.copy(status = if (zh) "请先打开本地文件夹" else "Open a local folder first") }
            return
        }
        if (!svc.capabilityGranted("internet")) {
            ui.update { it.copy(status = if (zh) "请先授权网络能力" else "Grant internet capability first") }
            return
        }
        try { shareServer?.stop() } catch (_: Exception) { }
        shareServer = null
        val server = LanShareServer(context, svc.openTree(context, treeUri), parent, allowLan, httpPort.coerceIn(1024, 65535), ftpPort.coerceIn(1024, 65535))
        val httpOk = if (http) server.startHttp() else false
        val ftpOk = if (ftp) server.startFtp() else false
        if (!httpOk && !ftpOk) {
            server.stop()
            ui.update { it.copy(status = if (zh) "分享服务器启动失败" else "Share server failed to start") }
            return
        }
        shareServer = server
        val host = if (allowLan) localShareAddresses() else "127.0.0.1"
        val lines = ArrayList<String>()
        if (httpOk) lines.add("HTTP http://$host:${server.httpPort}/")
        if (ftpOk) lines.add("FTP ftp://$host:${server.ftpPort}/ (anonymous read-only)")
        val status = lines.joinToString(" · ")
        ui.update { it.copy(shareStatus = status, status = (if (zh) "分享已启动：" else "Sharing started: ") + status) }
        note((if (zh) "启动本地分享 " else "Started local share ") + status)
    }

    private fun stopShare(zh: Boolean) {
        try { shareServer?.stop() } catch (_: Exception) { }
        shareServer = null
        ui.update { it.copy(shareStatus = "", status = if (zh) "分享已停止" else "Share stopped") }
    }

    private fun rootModules(zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                try {
                    val result = svc.runRoot("for d in /data/adb/modules/*; do [ -d \"\$d\" ] || continue; n=\$(basename \"\$d\"); s=active; [ -f \"\$d/disable\" ] && s=disabled; [ -f \"\$d/remove\" ] && s=remove; echo \"\$n \$s\"; done", 10, 32 * 1024, false)
                    val text = if (result.ok()) result.output().ifBlank { if (zh) "未发现 Root 模块" else "No root modules found" } else "status=" + result.status()
                    ui.update { it.copy(reportDialog = (if (zh) "Root 模块" else "Root modules") to text, status = if (zh) "已读取 Root 模块" else "Root modules loaded") }
                } catch (error: Exception) { ui.update { it.copy(status = (if (zh) "读取 Root 模块失败：" else "Root modules failed: ") + error.javaClass.simpleName) } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun toggleRootModule(name: String, enable: Boolean, zh: Boolean) {
        if (!Regex("[A-Za-z0-9_.-]{1,80}").matches(name)) { ui.update { it.copy(status = if (zh) "模块名无效" else "Invalid module name") }; return }
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                try {
                    val command = if (enable) "rm -f /data/adb/modules/'$name'/disable" else "touch /data/adb/modules/'$name'/disable"
                    val result = svc.runRoot(command, 8, 8 * 1024, false)
                    val text = (if (enable) (if (zh) "已启用模块：" else "Enabled module: ") else (if (zh) "已禁用模块（重启后生效）：" else "Disabled module (applies after reboot): ")) + name + " · " + result.status()
                    ui.update { it.copy(status = text) }
                    note(text)
                } catch (error: Exception) { ui.update { it.copy(status = (if (zh) "切换模块失败：" else "Toggle module failed: ") + error.javaClass.simpleName) } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun probeVolumes(zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                try {
                    val command = "echo '=== mapper ==='; ls -1 /dev/block/mapper 2>/dev/null; " +
                        "echo '=== encrypted mounts ==='; mount 2>/dev/null | grep -Ei 'gocryptfs|encfs|fuse|/dev/block/mapper' | head -n 80; " +
                        "echo '=== tools ==='; command -v gocryptfs encfs fusermount fusermount3 2>/dev/null; " +
                        "echo '=== fstab ==='; cat /data/adb/.fstab 2>/dev/null | head -n 40"
                    val result = svc.runRoot(command, 12, 64 * 1024, false)
                    val text = if (result.ok()) result.output().ifBlank { if (zh) "没有加密卷信息" else "No encrypted volume info" } else "status=" + result.status()
                    ui.update { it.copy(reportDialog = (if (zh) "加密卷探测" else "Encrypted volume probe") to text, status = if (zh) "已探测加密卷" else "Volume probe complete") }
                } catch (error: Exception) { ui.update { it.copy(status = (if (zh) "加密卷探测失败：" else "Volume probe failed: ") + error.javaClass.simpleName) } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    private fun mountEncryptedVolume(cipherDir: String, mountDir: String, password: String, zh: Boolean) {
        val cipher = cipherDir.trim()
        val mount = mountDir.trim()
        if (!cipher.startsWith("/") || !mount.startsWith("/") || cipher.length > 1024 || mount.length > 1024 ||
            cipher.contains('\n') || mount.contains('\n') || password.isEmpty() || password.length > 512) {
            ui.update { it.copy(status = if (zh) "加密卷路径或密码无效" else "Invalid volume path or password") }
            return
        }
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(status = if (zh) "正在挂载加密卷…" else "Mounting encrypted volume…") }
        try {
            scope.submit {
                try {
                    val passFile = "/data/local/tmp/yfiles-mount-" + System.currentTimeMillis() + ".pass"
                    val encoded = Base64.encodeToString(password.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
                    val command = "umask 077; printf %s '$encoded' | base64 -d > $passFile; chmod 600 $passFile; " +
                        "mkdir -p ${shellQuote(mount)}; " +
                        "if command -v gocryptfs >/dev/null 2>&1; then gocryptfs -passfile $passFile -nonempty ${shellQuote(cipher)} ${shellQuote(mount)}; RC=\$?; " +
                        "elif command -v encfs >/dev/null 2>&1; then encfs --stdinpass ${shellQuote(cipher)} ${shellQuote(mount)} < $passFile; RC=\$?; " +
                        "else echo 'gocryptfs/encfs not installed'; RC=127; fi; " +
                        "rm -f $passFile; echo MOUNT_RC=\$RC; exit \$RC"
                    val result = svc.runRoot(command, 25, 64 * 1024, false)
                    val text = "status=" + result.status() + "\n" + result.output().ifBlank { if (zh) "无输出" else "No output" }
                    if (active.get()) ui.update { it.copy(reportDialog = (if (zh) "挂载加密卷" else "Mount encrypted volume") to text, status = if (result.ok()) (if (zh) "加密卷挂载命令已执行" else "Mount command completed") else (if (zh) "加密卷挂载失败" else "Mount failed")) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "挂载加密卷失败：" else "Mount failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun unmountEncryptedVolume(mountDir: String, zh: Boolean) {
        val mount = mountDir.trim()
        if (!mount.startsWith("/") || mount.length > 1024 || mount.contains('\n')) {
            ui.update { it.copy(status = if (zh) "挂载点无效" else "Invalid mount point") }
            return
        }
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(status = if (zh) "正在卸载加密卷…" else "Unmounting encrypted volume…") }
        try {
            scope.submit {
                try {
                    val command = "if command -v fusermount >/dev/null 2>&1; then fusermount -u ${shellQuote(mount)}; " +
                        "elif command -v fusermount3 >/dev/null 2>&1; then fusermount3 -u ${shellQuote(mount)}; " +
                        "else umount ${shellQuote(mount)}; fi; RC=\$?; echo UNMOUNT_RC=\$RC; exit \$RC"
                    val result = svc.runRoot(command, 15, 32 * 1024, false)
                    val text = "status=" + result.status() + "\n" + result.output().ifBlank { if (zh) "无输出" else "No output" }
                    if (active.get()) ui.update { it.copy(reportDialog = (if (zh) "卸载加密卷" else "Unmount encrypted volume") to text, status = if (result.ok()) (if (zh) "加密卷已卸载" else "Unmounted") else (if (zh) "卸载失败" else "Unmount failed")) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "卸载加密卷失败：" else "Unmount failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun browseExtraArchive(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在读取压缩包…" else "Reading archive…") }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val staged = stageFile(context, item.uri(), item.name(), 512L * 1024 * 1024)
                    val rows = ArchiveSupport.list(staged, item.name()).map { e ->
                        TarRow(e.name, e.name.substringAfterLast('/'), e.directory, e.size, 0L)
                    }
                    if (active.get()) ui.update { it.copy(status = (if (zh) "归档条目：" else "Archive entries: ") + rows.size, tar = TarState(item.name(), rows)) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "读取压缩包失败：" else "Archive read failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun extractExtraArchive(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        val treeUri = tree ?: return
        val parent = path.lastOrNull() ?: return
        val scope = worker ?: return
        ui.update { it.copy(status = if (zh) "正在解压…" else "Extracting…") }
        try {
            scope.submit {
                try {
                    val staged = stageFile(context, item.uri(), item.name(), 512L * 1024 * 1024)
                    val rootName = item.name().substringBeforeLast('.').ifBlank { "archive" }
                    val count = ArchiveSupport.extract(staged, item.name(), services!!.openTree(context, treeUri), parent, context.contentResolver, rootName.take(120))
                    if (active.get()) {
                        ui.update { it.copy(status = (if (zh) "已解压条目：" else "Extracted entries: ") + count) }
                        load(zh)
                    }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "解压失败：" else "Extraction failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun fileScope(action: String, packages: List<String>, zh: Boolean) {
        val svc = services ?: return
        val scope = worker ?: return
        ui.update { it.copy(pickerStatus = (if (zh) "正在查询作用域…" else "Checking scope…")) }
        try {
            scope.submit {
                try {
                    val args = JSONObject().put("action", action)
                    if (action == "request") {
                        args.put("includeDesired", true)
                        if (packages.isNotEmpty()) args.put("packages", JSONArray(packages))
                    }
                    val response = pluginHost.call("files.scope", args)
                    val text = buildString {
                        append(if (zh) "作用域操作：" else "Scope action: ").append(action).append(" · ").append(response.optString("status"))
                        if (response.optString("reason").isNotBlank()) append(" ").append(response.optString("reason"))
                        append("\nconnected=").append(response.optBoolean("connected"))
                        if (response.has("scope")) append("\nscope=").append(response.optJSONArray("scope"))
                        if (response.has("desired")) append("\ndesired=").append(response.optJSONArray("desired"))
                        if (response.has("running")) append("\nrunning=").append(response.optJSONArray("running"))
                        if (response.has("requested")) append("\nrequested=").append(response.optJSONArray("requested"))
                        if (response.has("processes")) append("\nreloaded=").append(response.optJSONArray("processes"))
                    }
                    if (active.get()) ui.update { it.copy(pickerStatus = text.take(5000)) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(pickerStatus = (if (zh) "作用域查询失败：" else "Scope call failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(pickerStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun registerAutomationReceiver(context: Context) {
        try { automationReceiver?.let { context.unregisterReceiver(it) } } catch (_: Exception) { }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val pending = goAsync()
                val scope = worker
                if (scope == null) {
                    sendAutomationResult(c, intent, false, "busy")
                    pending.finish()
                    return
                }
                try {
                    scope.submit {
                        try {
                            val result = handleAutomation(c, intent)
                            sendAutomationResult(c, intent, result.first, result.second, result.third)
                        } catch (error: Throwable) {
                            sendAutomationResult(c, intent, false, error.message ?: error.javaClass.simpleName)
                        } finally {
                            pending.finish()
                        }
                        null
                    }
                } catch (_: RuntimeException) {
                    sendAutomationResult(c, intent, false, "busy")
                    pending.finish()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction("com.yagay." + "ysuite.yfiles.COPY")
            addAction("com.yagay." + "ysuite.yfiles.MOVE")
            addAction("com.yagay." + "ysuite.yfiles.ARCHIVE")
            addAction("com.yagay." + "ysuite.yfiles.NETWORK_UPLOAD")
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
            automationReceiver = receiver
        } catch (_: Exception) { automationReceiver = null }
    }

    private fun sendAutomationResult(context: Context, request: Intent, success: Boolean, message: String, taskId: String? = null) {
        val callback = request.getStringExtra("callback_action")?.takeIf { it.isNotBlank() } ?: "com.yagay." + "ysuite.yfiles.RESULT"
        val result = Intent(callback)
        val pkg = request.getStringExtra("callback_package")
        if (!pkg.isNullOrBlank()) result.setPackage(pkg)
        result.putExtra("request_id", request.getStringExtra("request_id"))
        result.putExtra("success", success)
        result.putExtra("message", message)
        if (taskId != null) result.putExtra("task_id", taskId)
        runCatching { context.sendBroadcast(result) }
    }

    private fun automationSourceName(uri: Uri): String {
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: uri.lastPathSegment ?: "file"
        return id.substringAfterLast('/').substringAfterLast(':').ifBlank { "file" }.take(180)
    }

    private fun decodeAutomationRefs(raw: String?): List<Pair<String, String>> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val path = obj.optString("path")
                if (path.isNotBlank()) out.add(obj.optString("provider", "content") to path)
            }
        } catch (_: Exception) { }
        return out
    }

    private fun decodeAutomationRef(raw: String?): Pair<String, String>? {
        if (raw.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(raw)
            val path = obj.optString("path")
            if (path.isBlank()) null else obj.optString("provider", "content") to path
        } catch (_: Exception) { null }
    }

    private fun handleAutomation(context: Context, intent: Intent): Triple<Boolean, String, String?> {
        val values = config?.snapshot()?.values()
        if (values?.flag("automationEnabled", false) != true) return Triple(false, "YFiles automation disabled", null)
        val svc = services ?: return Triple(false, "services unavailable", null)
        val action = intent.action.orEmpty()
        val sources = decodeAutomationRefs(intent.getStringExtra("sources_json"))
        val destination = decodeAutomationRef(intent.getStringExtra("destination_json"))
        if (sources.isEmpty()) return Triple(false, "No sources supplied", null)
        val dest = destination ?: return Triple(false, "No destination supplied", null)
        if (action == "com.yagay." + "ysuite.yfiles.NETWORK_UPLOAD") {
            var done = 0
            for (ref in sources) {
                val uri = Uri.parse(ref.second)
                val name = automationSourceName(uri)
                val bytes = readPrefix(context, uri, 64 * 1024 * 1024)
                when (dest.first) {
                    "remote" -> {
                        val conn = ui.value.remoteConnections.firstOrNull { it.name == dest.second || it.id == dest.second }
                            ?: return Triple(false, "Remote connection not found: " + dest.second, null)
                        val target = when (conn.protocol) {
                            "smb" -> if (conn.path.isBlank()) name else conn.path.trimEnd('/') + "/" + name
                            else -> (if (conn.path.isBlank()) "/" else conn.path.trimEnd('/')) + "/" + name
                        }
                        RemoteClient(svc, conn).put(target, bytes)
                    }
                    "cloud" -> {
                        val account = ui.value.cloudAccounts.firstOrNull { it.name == dest.second || it.id == dest.second }
                            ?: return Triple(false, "Cloud account not found: " + dest.second, null)
                        CloudClient(svc, account.provider, account.token).put(if (account.provider == "google") "root" else "", name, bytes)
                    }
                    else -> return Triple(false, "Unsupported upload destination provider: " + dest.first, null)
                }
                done++
            }
            return Triple(true, "Uploaded " + done + " file(s)", null)
        }
        val destUri = Uri.parse(dest.second)
        val destTree = runCatching { svc.openTree(context, destUri) }.getOrNull()
        val parent = destTree?.root() ?: destUri
        if (action == "com.yagay." + "ysuite.yfiles.ARCHIVE") {
            val name = intent.getStringExtra("name").orEmpty().ifBlank { "archive.zip" }
            val zipUri = DocumentsContract.createDocument(context.contentResolver, parent, "application/zip", name)
                ?: throw IOException("Destination refused archive creation")
            var complete = false
            try {
                val raw = context.contentResolver.openOutputStream(zipUri, "w") ?: throw IOException("Archive stream unavailable")
                ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
                    val used = HashSet<String>()
                    for (ref in sources) {
                        val uri = Uri.parse(ref.second)
                        var entry = automationSourceName(uri)
                        if (!used.add(entry)) entry = used.size.toString() + "_" + entry
                        zip.putNextEntry(ZipEntry(entry))
                        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Source unavailable: " + entry)
                        input.use { it.copyTo(zip, 64 * 1024) }
                        zip.closeEntry()
                    }
                }
                complete = true
                return Triple(true, "Archive created: " + name, null)
            } finally {
                if (!complete) runCatching { DocumentsContract.deleteDocument(context.contentResolver, zipUri) }
            }
        }
        val move = action == "com.yagay." + "ysuite.yfiles.MOVE"
        var done = 0
        for (ref in sources) {
            val uri = Uri.parse(ref.second)
            val name = automationSourceName(uri)
            copyFile(context, uri, parent, name, context.contentResolver.getType(uri))
            if (move) {
                val deleted = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false) ||
                    runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
                if (!deleted) return Triple(false, "Copied " + done + " file(s), but could not delete source: " + name, null)
            }
            done++
        }
        return Triple(true, (if (move) "Moved " else "Copied ") + done + " file(s)", null)
    }

    private fun saveAutomationEnabled(enabled: Boolean, zh: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val cur = store.refresh()
                    if (store.patch(cur.revision(), mapOf("automationEnabled" to enabled)) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yfiles", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    ui.update { it.copy(status = if (enabled) (if (zh) "自动化广播 API 已启用" else "Automation broadcast API enabled") else (if (zh) "自动化广播 API 已禁用" else "Automation broadcast API disabled")) }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun pluginTrustKey(pkg: String, cert: String): String = pkg + "|" + cert.lowercase(Locale.ROOT)

    private fun readPluginTrust(): JSONObject {
        return try { JSONObject(config?.snapshot()?.values()?.text("pluginTrust", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
    }

    private fun pluginCertSha256(pm: PackageManager, pkg: String): String? = runCatching {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val sig = info.signingInfo?.apkContentsSigners?.firstOrNull()
            ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
            ?: return@runCatching null
        MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString(":") { "%02X".format(it) }
    }.getOrNull()

    private fun refreshExternalPlugins(context: Context, zh: Boolean) {
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val pm = context.packageManager
                    val resolved = pm.queryIntentServices(Intent("com.yagay." + "ysuite.yfiles.PLUGIN"), PackageManager.MATCH_ALL)
                    val trust = readPluginTrust()
                    val out = ArrayList<ExternalPluginInfo>()
                    for (ri in resolved) {
                        val si = ri.serviceInfo ?: continue
                        val pkg = si.packageName ?: continue
                        val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                        val cert = pluginCertSha256(pm, pkg).orEmpty()
                        out.add(ExternalPluginInfo(pkg, si.name, label, cert, trust.optBoolean(pluginTrustKey(pkg, cert), false)))
                    }
                    if (active.get()) ui.update { it.copy(externalPlugins = out.distinctBy { it.packageName + "|" + it.serviceName }, status = (if (zh) "发现外部插件：" else "External plugins found: ") + out.size) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "扫描外部插件失败：" else "Plugin scan failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun setExternalPluginTrust(info: ExternalPluginInfo, approved: Boolean, zh: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val cur = store.refresh()
                    val trust = try { JSONObject(cur.values().text("pluginTrust", "{}")) } catch (_: Exception) { JSONObject() }
                    trust.put(pluginTrustKey(info.packageName, info.certificateSha256), approved)
                    if (store.patch(cur.revision(), mapOf("pluginTrust" to trust.toString())) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (active.get()) ui.update { it.copy(externalPlugins = it.externalPlugins.map { p -> if (p.packageName == info.packageName && p.serviceName == info.serviceName) p.copy(approved = approved) else p }, status = (if (approved) (if (zh) "已信任插件：" else "Plugin approved: ") else (if (zh) "已撤销信任：" else "Plugin revoked: ")) + info.packageName) }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存插件信任失败" else "Plugin trust save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun inspectExternalPlugin(context: Context, info: ExternalPluginInfo, zh: Boolean) {
        val app = context.applicationContext
        val descriptor = "com.yagay." + "ysuite.feature.yfiles.plugin.IYFilesPlugin"
        var done = false
        var connection: ServiceConnection? = null
        fun finish(success: Boolean, text: String) {
            if (done) return
            done = true
            connection?.let { runCatching { app.unbindService(it) } }
            ui.update { it.copy(reportDialog = (if (zh) "外部插件" else "External plugin") + " · " + info.label to text, status = if (success) (if (zh) "外部插件检查完成" else "Plugin inspected") else (if (zh) "外部插件检查失败" else "Plugin inspect failed")) }
        }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) { finish(false, "No binder"); return }
                try {
                    fun transactInt(code: Int): Int {
                        val data = Parcel.obtain(); val reply = Parcel.obtain()
                        try {
                            data.writeInterfaceToken(descriptor)
                            binder.transact(code, data, reply, 0)
                            reply.readException()
                            return reply.readInt()
                        } finally { reply.recycle(); data.recycle() }
                    }
                    fun transactString(code: Int, arg: String? = null): String {
                        val data = Parcel.obtain(); val reply = Parcel.obtain()
                        try {
                            data.writeInterfaceToken(descriptor)
                            if (arg != null) data.writeString(arg)
                            binder.transact(code, data, reply, 0)
                            reply.readException()
                            return reply.readString().orEmpty()
                        } finally { reply.recycle(); data.recycle() }
                    }
                    val version = transactInt(1)
                    val description = transactString(2)
                    finish(true, "protocolVersion=$version\n" + description)
                } catch (error: Exception) {
                    finish(false, error.javaClass.simpleName + ": " + (error.message ?: ""))
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) { }
        }
        connection = conn
        val intent = Intent("com.yagay." + "ysuite.yfiles.PLUGIN").setComponent(ComponentName(info.packageName, info.serviceName))
        val bound = runCatching { app.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) {
            finish(false, "bindService returned false")
            return
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (!done) finish(false, "timeout") }, 5000)
    }

    private fun uploadItemToRemote(context: Context, item: YHostedDocumentTree.Item, conn: RemoteConnection, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(status = (if (zh) "正在上传到远程：" else "Uploading to remote: ") + conn.name) }
        try {
            scope.submit {
                try {
                    val bytes = readPrefix(context, item.uri(), 64 * 1024 * 1024)
                    val folder = if (ui.value.remoteTitle == conn.name) ui.value.remotePath else conn.path
                    val target = when (conn.protocol) {
                        "smb" -> if (folder.isBlank()) item.name() else folder.trimEnd('/') + "/" + item.name()
                        "webdav" -> {
                            if (folder.startsWith("http://") || folder.startsWith("https://")) folder.trimEnd('/') + "/" + item.name()
                            else if (folder.isBlank()) item.name() else folder.trimEnd('/') + "/" + item.name()
                        }
                        else -> (if (folder.isBlank()) "/" else folder.trimEnd('/')) + "/" + item.name()
                    }
                    RemoteClient(svc, conn).put(target, bytes)
                    if (active.get()) ui.update { it.copy(status = (if (zh) "已上传：" else "Uploaded: ") + item.name() + " → " + conn.name + " · " + bytes.size + " B") }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "上传失败：" else "Upload failed: ") + error.javaClass.simpleName + " " + (error.message ?: "")) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun uploadItemToCloud(context: Context, item: YHostedDocumentTree.Item, account: CloudAccount, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(status = (if (zh) "正在上传到云盘：" else "Uploading to cloud: ") + account.name) }
        try {
            scope.submit {
                try {
                    val bytes = readPrefix(context, item.uri(), 64 * 1024 * 1024)
                    val folder = when {
                        ui.value.remoteCloud && ui.value.remoteTitle == account.name -> ui.value.remotePath
                        account.provider == "google" -> "root"
                        else -> ""
                    }
                    CloudClient(svc, account.provider, account.token).put(folder, item.name(), bytes)
                    if (active.get()) ui.update { it.copy(status = (if (zh) "已上传：" else "Uploaded: ") + item.name() + " → " + account.name + " · " + bytes.size + " B") }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "上传失败：" else "Upload failed: ") + error.javaClass.simpleName + " " + (error.message ?: "")) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun cancelSecondPicker() {
        val old = secondRequest
        secondRequest = null
        if (old != null) try { old.close() } catch (_: Exception) { }
    }

    private fun requestSecondTree(context: Context, zh: Boolean) {
        val svc = services ?: return
        if (!svc.capabilityGranted("documents")) {
            ui.update { it.copy(status = if (zh) "请先授权文件夹访问能力" else "Grant documents capability first") }
            return
        }
        cancelSecondPicker()
        try {
            secondRequest = svc.requestTree { selection ->
                cancelSecondPicker()
                val chosen = selection.tree()
                if (selection.readable() && chosen != null) openSecondTree(context, chosen, zh)
                else ui.update { it.copy(status = if (zh) "未获得第二窗格文件夹读取权限" else "Second pane folder read permission not granted") }
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "文件夹选择器不可用" else "Folder picker unavailable") } }
    }

    private fun openSecondTree(context: Context, chosen: Uri, zh: Boolean) {
        secondTree = chosen
        synchronized(secondPath) { secondPath.clear(); secondPath.addLast(chosen) }
        loadSecond(context, zh)
    }

    private fun loadSecond(context: Context, zh: Boolean) {
        val treeUri = secondTree ?: return
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val current = synchronized(secondPath) { secondPath.lastOrNull() } ?: treeUri
                    val tree = services!!.openTree(context, treeUri)
                    val rows = tree.list(current)
                    val label = try { DocumentsContract.getDocumentId(current) } catch (_: Exception) { current.toString() }
                    if (active.get()) ui.update { it.copy(secondRows = rows, secondPathLabel = label, secondSelected = true, status = (if (zh) "第二窗格条目：" else "Second pane entries: ") + rows.size) }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "读取第二窗格失败：" else "Second pane read failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun secondGoUp(context: Context, zh: Boolean) {
        var canGo = false
        synchronized(secondPath) { if (secondPath.size > 1) { secondPath.removeLast(); canGo = true } }
        if (canGo) loadSecond(context, zh)
    }

    private fun secondOpen(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        if (item.directory()) {
            synchronized(secondPath) { secondPath.addLast(item.uri()) }
            loadSecond(context, zh)
            return
        }
        val treeUri = tree
        val parent = path.lastOrNull()
        if (treeUri == null || parent == null) {
            ui.update { it.copy(status = if (zh) "请先在主窗格打开本地文件夹" else "Open a primary local folder first") }
            return
        }
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val targetTree = services!!.openTree(context, treeUri)
                    val result = copyFile(context, item.uri(), parent, item.name(), item.mime())
                    if (result == null) throw IOException("copy refused")
                    if (active.get()) {
                        ui.update { it.copy(status = (if (zh) "已从第二窗格复制：" else "Copied from second pane: ") + item.name()) }
                        load(zh)
                    }
                } catch (error: Exception) {
                    if (active.get()) ui.update { it.copy(status = (if (zh) "复制失败：" else "Copy failed: ") + error.javaClass.simpleName) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun openItem(context: Context, item: YHostedDocumentTree.Item, zh: Boolean) {
        if (item.directory()) {
            navigateTo(item, zh)
            return
        }
        try {
            val currentTree = tree ?: return
            context.startActivity(services!!.openTree(context, currentTree).openIntent(item))
        } catch (_: RuntimeException) {
            ui.update { it.copy(status = if (zh) "没有可用的文件查看器" else "No file viewer available") }
        }
    }

    private fun propertiesText(item: YHostedDocumentTree.Item, zh: Boolean): String {
        val sizeText = if (item.bytes() < 0) "—" else item.bytes().toString() + " B (" + item.bytes() / 1024 + " KiB)"
        val timeText = if (item.modified() > 0) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(item.modified())) else "—"
        val docId = try { DocumentsContract.getDocumentId(item.uri()) } catch (_: Exception) { item.uri().toString() }
        return (if (zh) "名称：" else "Name: ") + item.name() +
            (if (zh) "\n类型：" else "\nType: ") + (if (item.directory()) (if (zh) "文件夹" else "Folder") else (item.mime() ?: "—")) +
            (if (zh) "\n大小：" else "\nSize: ") + sizeText +
            (if (zh) "\n修改时间：" else "\nModified: ") + timeText +
            (if (zh) "\n文档 ID：" else "\nDocument ID: ") + docId +
            (if (zh) "\nURI：" else "\nURI: ") + item.uri()
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YFiles diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("shareStatus=" + state.shareStatus)
        appendLine("pickerStatus=" + state.pickerStatus)
        appendLine("treeSelected=" + state.treeSelected + " pathDepth=" + state.pathDepth)
        appendLine("rows=" + state.rows.size + " bookmarks=" + state.bookmarks.size)
        appendLine("remoteConnections=" + state.remoteConnections.size + " cloudAccounts=" + state.cloudAccounts.size)
        try {
            appendLine("config=" + JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
    })

    override fun backupData(): String = PluginBackup.create("yfiles", config)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "yfiles")
        val changed = PluginBackup.restoreConfig(payload, config)
        PluginBackup.success(configKeys = changed)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val zh = context.resources.configuration.locales[0].language == "zh"
        val state by ui.collectAsState()
        val initial = remember { config?.snapshot()?.values() }

        var tab by rememberSaveable { mutableIntStateOf(0) }
        var searchQuery by rememberSaveable { mutableStateOf("") }
        var sortIndex by rememberSaveable { mutableIntStateOf(0) }
        var directionIndex by rememberSaveable { mutableIntStateOf(0) }
        var foldersFirst by rememberSaveable { mutableStateOf(true) }
        var hideHidden by rememberSaveable { mutableStateOf(false) }
        var showFileTools by rememberSaveable { mutableStateOf(false) }

        var newFileOpen by remember { mutableStateOf(false) }
        var newFolderOpen by remember { mutableStateOf(false) }
        var renameTarget by remember { mutableStateOf<YHostedDocumentTree.Item?>(null) }
        var deleteTarget by remember { mutableStateOf<YHostedDocumentTree.Item?>(null) }
        var secureDeleteTarget by remember { mutableStateOf<YHostedDocumentTree.Item?>(null) }
        var encryptTarget by remember { mutableStateOf<YHostedDocumentTree.Item?>(null) }
        var decryptTarget by remember { mutableStateOf<YHostedDocumentTree.Item?>(null) }
        var addConnectionOpen by remember { mutableStateOf(false) }
        var addCloudOpen by remember { mutableStateOf(false) }
        var remoteConnTarget by remember { mutableStateOf<RemoteConnection?>(null) }
        var remoteCloudTarget by remember { mutableStateOf<CloudAccount?>(null) }
        var shareHttp by rememberSaveable { mutableStateOf(initial?.integer("shareHttpPort", 8080) != 0) }
        var shareFtp by rememberSaveable { mutableStateOf(initial?.integer("shareFtpPort", 2121) != 0) }
        var shareAllowLan by rememberSaveable { mutableStateOf(initial?.flag("shareAllowLan", false) ?: false) }
        var shareHttpPort by rememberSaveable { mutableStateOf((initial?.integer("shareHttpPort", 8080) ?: 8080).coerceAtLeast(1024).toString()) }
        var shareFtpPort by rememberSaveable { mutableStateOf((initial?.integer("shareFtpPort", 2121) ?: 2121).coerceAtLeast(1024).toString()) }
        var editSharePortsOpen by remember { mutableStateOf(false) }
        var rootModulePromptOpen by remember { mutableStateOf(false) }
        var mountVolumePromptOpen by remember { mutableStateOf(false) }
        var unmountVolumePromptOpen by remember { mutableStateOf(false) }
        var uploadTarget by remember { mutableStateOf<YHostedDocumentTree.Item?>(null) }
        var automationEnabled by rememberSaveable { mutableStateOf(initial?.flag("automationEnabled", false) ?: false) }
        var pluginChoice by remember { mutableStateOf<ExternalPluginInfo?>(null) }

        val sortValues = listOf("name", "date", "size", "type")
        val directionValues = listOf("system", "ascending", "descending")
        var pickerTargets by rememberSaveable { mutableStateOf(initial?.text("targets", "") ?: "") }
        var pickerSortIndex by rememberSaveable { mutableIntStateOf(maxOf(0, listOf("system", "name", "date", "size", "type").indexOf(initial?.text("sort", "system") ?: "system"))) }
        var pickerDirectionIndex by rememberSaveable { mutableIntStateOf(maxOf(0, directionValues.indexOf(initial?.text("direction", "system") ?: "system"))) }
        var pickerLocalOnly by rememberSaveable { mutableStateOf(initial?.flag("localOnly", false) ?: false) }
        var pickerAllowMultiple by rememberSaveable { mutableStateOf(initial?.flag("allowMultiple", false) ?: false) }
        var pickerInitialUri by rememberSaveable { mutableStateOf(initial?.text("initialUri", "") ?: "") }
        var editPickerTargetsOpen by remember { mutableStateOf(false) }
        var editPickerInitialUriOpen by remember { mutableStateOf(false) }

        var renamePrefix by rememberSaveable { mutableStateOf("") }
        var renameSuffix by rememberSaveable { mutableStateOf("") }
        var renameNumbering by rememberSaveable { mutableStateOf(true) }
        var renameFind by rememberSaveable { mutableStateOf("") }
        var renameReplace by rememberSaveable { mutableStateOf("") }
        var renameRegex by rememberSaveable { mutableStateOf(false) }
        var confirmBatchRename by remember { mutableStateOf(false) }
        var confirmRestoreDisplay by remember { mutableStateOf(false) }
        var editPrefixOpen by remember { mutableStateOf(false) }
        var editSuffixOpen by remember { mutableStateOf(false) }
        var editFindOpen by remember { mutableStateOf(false) }
        var editReplaceOpen by remember { mutableStateOf(false) }
        var chmodTarget by remember { mutableStateOf<YHostedDocumentTree.Item?>(null) }

        fun tr(en: String, cn: String) = if (zh) cn else en

        LaunchedEffect(zh) {
            loadBookmarks()
            if (tree != null) load(zh)
        }
        DisposableEffect(Unit) {
            onDispose {
                cancelPicker()
                generation.incrementAndGet()
            }
        }

        val dateFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
        val shown = remember(state.rows, searchQuery, sortIndex, directionIndex, foldersFirst, hideHidden) {
            val q = searchQuery.trim().lowercase(Locale.ROOT)
            val filtered = state.rows.filter { item ->
                val name = item.name() ?: return@filter false
                if (hideHidden && name.startsWith(".")) return@filter false
                name.lowercase(Locale.ROOT).contains(q)
            }.toMutableList()
            val cmp = when (sortIndex) {
                1 -> compareBy<YHostedDocumentTree.Item> { it.modified() }
                2 -> compareBy { it.bytes() }
                3 -> compareBy { it.mime() ?: "" }
                else -> compareBy { (it.name() ?: "").lowercase(Locale.ROOT) }
            }
            val ordered = if (directionIndex == 1) filtered.sortedWith(cmp.reversed()) else filtered.sortedWith(cmp)
            if (foldersFirst) ordered.sortedWith(compareBy<YHostedDocumentTree.Item> { if (it.directory()) 0 else 1 }.then(cmp.let { c -> if (directionIndex == 1) c.reversed() else c }))
            else ordered
        }

        val navItems = listOf(
            YHostedNavItem("overview", tr("Overview", "概览"), "home"),
            YHostedNavItem("files", tr("Files", "文件"), "folder"),
            YHostedNavItem("tools", tr("Tools", "工具"), "tune"),
            YHostedNavItem("remote", tr("Remote", "远程"), "link"),
            YHostedNavItem("share", tr("Share & integration", "分享与集成"), "share"),
            YHostedNavItem("settings", tr("Settings", "设置"), "display"),
        )
        var navPage by rememberSaveable { mutableStateOf("overview") }
        var toolsPage by rememberSaveable { mutableIntStateOf(0) }
        var sharePage by rememberSaveable { mutableIntStateOf(0) }
        val currentNav = when (navPage) {
            "display" -> "settings"
            "picker" -> "share"
            else -> navPage
        }
        LaunchedEffect(state.pdfPreview) {
            if (state.pdfPreview != null) { navPage = "tools"; toolsPage = 0 }
        }
        val currentPath = if (path.isEmpty()) "/" else "/" + (state.documentId.takeIf { it.isNotBlank() } ?: path.joinToString("/") { it.lastPathSegment.orEmpty() })
        val folderCount = state.rows.count { it.directory() }
        val fileCount = state.rows.size - folderCount
        val totalBytes = state.rows.sumOf { if (it.directory()) 0L else it.bytes().coerceAtLeast(0L) }
        val displaySortLabels = if (zh) listOf("名称", "日期", "大小", "类型") else listOf("Name", "Date", "Size", "Type")
        val renamePreview = shown.filter { !it.directory() }.take(4).map { item ->
            val filesShown = shown.filter { !it.directory() }
            val candidate = runCatching {
                renameCandidate(item.name(), renamePrefix.trim(), renameSuffix.trim(), renameNumbering,
                    filesShown.indexOf(item) + 1, renameFind, renameReplace, renameRegex)
            }.getOrDefault(item.name())
            YHostedDiffItem(item.name(), item.name(), candidate, changed = candidate != item.name())
        }
        fun entryOf(item: YHostedDocumentTree.Item): YHostedFileEntry = YHostedFileEntry(
            id = item.uri().toString(),
            name = item.name(),
            path = currentPath.trimEnd('/') + "/" + item.name(),
            directory = item.directory(),
            bytes = item.bytes(),
            modified = item.modified(),
            mime = item.mime().orEmpty()
        )
        fun chooseFolder() {
            if (!host.granted("documents")) {
                ui.update { it.copy(status = if (zh) "请先在“权限”页为 YFiles 授予文件夹访问能力" else "Grant the documents capability on the Permissions tab first") }
                navPage = "permissions"
                return
            }
            cancelPicker()
            try {
                request = services?.requestTree { result ->
                    cancelPicker()
                    if (!active.get()) return@requestTree
                    val chosen = result.tree()
                    if (result.readable() && chosen != null) openTree(chosen, zh)
                    else ui.update { it.copy(status = if (zh) "未获得文件夹读取权限" else "Folder read permission not granted") }
                }
            } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "请确认已授予文件夹访问能力后重试" else "Grant the documents capability and retry") } }
        }

        YHostedNavigationShell(navItems, currentNav, onSelect = { navPage = it.id }) {
            when (currentNav) {
                "overview" -> YPage {
                    val rootState = services?.permissions()?.root() ?: "unknown"
                    val rootStateText = when (rootState) {
                        "authorized" -> tr("Authorized", "已授权")
                        "denied" -> tr("Denied", "未授权")
                        "unknown" -> tr("Not checked", "未检测")
                        else -> rootState
                    }
                    val documentsGranted = host.granted("documents")
                    val shareActive = shareServer != null
                    val shareConfigured = shareHttp || shareFtp
                    val remoteTotal = state.remoteConnections.size + state.cloudAccounts.size
                    val automationActive = automationReceiver != null
                    val overall = when {
                        state.treeSelected -> PluginStatusState.READY
                        remoteTotal > 0 -> PluginStatusState.READY
                        shareActive -> PluginStatusState.VERIFIED
                        else -> PluginStatusState.NEEDS_SETUP
                    }
                    val summary = when (overall) {
                        PluginStatusState.NEEDS_SETUP -> tr("Choose a folder or configure a remote source", "请选择文件夹或配置远程来源")
                        PluginStatusState.VERIFIED -> tr("LAN share server is running", "局域网分享服务运行中")
                        else -> tr("Folder access is ready", "文件访问已就绪")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "$folderCount folder(s) · $fileCount file(s) · $remoteTotal remote source(s)",
                                "$folderCount 个文件夹 · $fileCount 个文件 · $remoteTotal 个远程来源"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "folder",
                                    tr("Folder browsing", "文件夹浏览"),
                                    if (state.treeSelected) PluginStatusState.READY else PluginStatusState.NEEDS_SETUP,
                                    if (state.treeSelected) tr("Current folder: $currentPath", "当前目录：$currentPath") else tr("Choose a folder through the system picker", "请通过系统选择器选择文件夹")
                                ),
                                PluginFeatureStatus(
                                    "remote",
                                    tr("Remote & cloud sources", "远程与云来源"),
                                    if (remoteTotal > 0) PluginStatusState.LOCAL else PluginStatusState.OFF,
                                    if (remoteTotal > 0) tr("${state.remoteConnections.size} remote connection(s) · ${state.cloudAccounts.size} cloud account(s)", "${state.remoteConnections.size} 个远程连接 · ${state.cloudAccounts.size} 个云账号") else tr("No remote source configured", "尚未配置远程来源")
                                ),
                                PluginFeatureStatus(
                                    "share",
                                    tr("LAN sharing", "局域网分享"),
                                    when {
                                        !shareConfigured -> PluginStatusState.OFF
                                        shareActive -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !shareConfigured -> tr("HTTP and FTP sharing are disabled", "HTTP 与 FTP 分享均未启用")
                                        shareActive -> tr("Share server is active on the configured ports", "分享服务正在配置端口运行")
                                        else -> tr("Sharing is configured but the server is not running", "分享已配置，但服务尚未运行")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "automation",
                                    tr("File automation", "文件自动化"),
                                    when {
                                        !automationEnabled -> PluginStatusState.OFF
                                        automationActive -> PluginStatusState.READY
                                        else -> PluginStatusState.PARTIAL
                                    },
                                    when {
                                        !automationEnabled -> tr("Automation is disabled", "自动化未启用")
                                        automationActive -> tr("Broadcast receiver is registered", "广播接收器已注册")
                                        else -> tr("Enabled; receiver is not registered yet", "已启用，接收器尚未注册")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "root",
                                    tr("Root & encrypted volumes", "Root 与加密卷"),
                                    if (rootState == "authorized") PluginStatusState.READY else PluginStatusState.NEEDS_SETUP,
                                    if (rootState == "authorized") tr("Root tools are available", "Root 工具可用") else tr("Requires Root authorization in YPlugs", "需在 YPlugs 授权 Root")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "folder",
                                    tr("Current folder", "当前文件夹"),
                                    if (state.treeSelected) currentPath else tr("No folder granted", "尚未授权文件夹"),
                                    listOf(
                                        PluginStatusRow(
                                            tr("Folder selected", "已选择文件夹"),
                                            if (state.treeSelected) tr("Yes", "是") else tr("No", "否"),
                                            currentPath,
                                            if (state.treeSelected) YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(tr("Items", "项目"), state.rows.size.toString(), tr("Visible in current folder", "当前目录项目"), YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Folders", "文件夹"), folderCount.toString(), tr("Subfolders", "子目录"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Files", "文件"), fileCount.toString(), tr("Files in current folder", "当前目录文件"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Size", "总大小"), if (totalBytes < 1024) "$totalBytes B" else "${totalBytes / 1024} KiB", tr("Files only", "仅文件"), YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Bookmarks", "收藏"), state.bookmarks.size.toString(), tr("Saved folder locations", "已保存文件夹位置"), if (state.bookmarks.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Second pane", "双窗格"), if (state.secondSelected) state.secondPathLabel else tr("Not selected", "未选择"), tr("Dual-pane workspace", "双窗格工作区"), if (state.secondSelected) YHostedTone.INFO else YHostedTone.NEUTRAL)
                                    )
                                ),
                                PluginStatusGroup(
                                    "integrations",
                                    tr("Tools & integrations", "工具与集成"),
                                    tr("$remoteTotal remote source(s) · ${state.externalPlugins.size} external plugin(s)", "$remoteTotal 个远程来源 · ${state.externalPlugins.size} 个外部插件"),
                                    listOf(
                                        PluginStatusRow(tr("Remote connections", "远程连接"), state.remoteConnections.size.toString(), tr("SFTP / WebDAV / SMB / FTP", "SFTP / WebDAV / SMB / FTP"), if (state.remoteConnections.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Cloud accounts", "云账号"), state.cloudAccounts.size.toString(), tr("Cloud drive accounts", "云盘账号"), if (state.cloudAccounts.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("LAN share", "局域网分享"), if (shareActive) tr("Running", "运行中") else if (shareConfigured) tr("Configured", "已配置") else tr("Disabled", "未启用"), "HTTP ${shareHttpPort} · FTP ${shareFtpPort}", if (shareActive) YHostedTone.SUCCESS else if (shareConfigured) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("File automation", "文件自动化"), if (automationEnabled) tr("Enabled", "已启用") else tr("Disabled", "已关闭"), if (automationActive) tr("Receiver registered", "接收器已注册") else tr("Receiver inactive", "接收器未注册"), if (automationEnabled && automationActive) YHostedTone.SUCCESS else if (automationEnabled) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("External plugins", "外部插件"), state.externalPlugins.size.toString(), tr("Approved integration services", "已批准集成服务"), if (state.externalPlugins.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Documents capability", "文档能力"), if (documentsGranted) tr("Granted", "已授权") else tr("Not granted", "未授权"), tr("Managed by the YPlugs plugin card", "由 YPlugs 插件卡片管理"), if (documentsGranted) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                        PluginStatusRow("Root", rootStateText, tr("Root modules and encrypted volumes", "Root 模块与加密卷"), if (rootState == "authorized") YHostedTone.SUCCESS else YHostedTone.WARNING)
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Plugin runtime", "插件运行状态"),
                                    state.status.ifBlank { tr("Idle", "空闲") },
                                    listOf(
                                        PluginStatusRow(tr("Recent status", "最近状态"), state.status.ifBlank { "—" }, tr("Latest operation result", "最近一次操作结果"), if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Share status", "分享状态"), state.shareStatus.ifBlank { "—" }, tr("LAN share server", "局域网分享服务"), if (state.shareStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Picker status", "选择器状态"), state.pickerStatus.ifBlank { "—" }, tr("External picker integration", "外部选择器集成"), if (state.pickerStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Remote view", "远程视图"), state.remoteTitle.ifBlank { "—" }, state.remotePath, if (state.remoteTitle.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("Items", "项目"), state.rows.size.toString(), currentPath, YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Folders / files", "文件夹 / 文件"), "$folderCount / $fileCount", tr("Current folder", "当前文件夹"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Size", "总大小"), if (totalBytes < 1024) "$totalBytes B" else "${totalBytes / 1024} KiB", tr("Files only", "仅文件"), YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Remote sources", "远程来源"), remoteTotal.toString(), "${state.remoteConnections.size} / ${state.cloudAccounts.size}", YHostedTone.INFO),
                                PluginStatusMetric(tr("LAN share", "局域网分享"), if (shareActive) tr("Running", "运行中") else if (shareConfigured) tr("Configured", "已配置") else tr("Disabled", "未启用"), "HTTP $shareHttpPort · FTP $shareFtpPort", if (shareActive) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("External plugins", "外部插件"), state.externalPlugins.size.toString(), tr("Approved integrations", "已批准集成"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Picker targets", "选择器目标"), pickerTargets.split(Regex("[,;\\s]+")).count { it.isNotBlank() }.toString(), tr("DocumentsUI enhancement", "DocumentsUI 增强"), YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Bookmarks / pane", "收藏 / 双窗格"), "${state.bookmarks.size} / ${if (state.secondSelected) 1 else 0}", if (state.secondSelected) state.secondPathLabel else tr("Second pane not set", "未设置第二窗格"), YHostedTone.NEUTRAL)
                            ),
                        ),
                        zh = zh,
                        pluginId = "yfiles",
                        onRefresh = {
                            loadBookmarks()
                            if (tree != null) load(zh)
                        }
                    )
                }
                "files" -> Column(Modifier.fillMaxSize()) {
                    if (state.status.isNotBlank()) {
                        YHostedBanner(text = state.status, tone = YHostedTone.INFO, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                    YHostedActionRow(
                        title = tr("Current folder", "当前文件夹"),
                        summary = if (state.treeSelected) currentPath else tr("No folder granted yet", "尚未授权文件夹"),
                        icon = "folder",
                        value = if (state.treeSelected) state.rows.size.toString() else tr("Choose", "选择"),
                        onClick = { chooseFolder() }
                    )
                    YHostedActionRow(
                        title = tr("Sort & filter", "排序与筛选"),
                        summary = displaySortLabels.getOrElse(sortIndex) { displaySortLabels[0] } + " · " +
                            (if (directionIndex == 1) tr("Descending", "降序") else tr("Ascending", "升序")) +
                            (if (foldersFirst) " · " + tr("Folders first", "文件夹优先") else "") +
                            (if (hideHidden) " · " + tr("Dotfiles hidden", "隐藏点文件") else ""),
                        icon = "tune",
                        value = if (showFileTools) tr("Hide", "收起") else tr("Edit", "调整"),
                        onClick = { showFileTools = !showFileTools }
                    )
                    if (showFileTools) {
                        YHostedChoiceRow(tr("Sort by", "排序"), displaySortLabels, sortIndex, { sortIndex = it })
                        YHostedChoiceRow(tr("Direction", "方向"), if (zh) listOf("升序", "降序") else listOf("Ascending", "Descending"), directionIndex, { directionIndex = it })
                        YHostedSwitchRow(tr("Folders first", "文件夹优先"), foldersFirst, { foldersFirst = it })
                        YHostedSwitchRow(tr("Hide dotfiles", "隐藏以 . 开头的项目"), hideHidden, { hideHidden = it })
                    }
                    if (!state.treeSelected) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            YHostedEmptyState(
                                title = tr("Choose a folder", "请选择文件夹"),
                                summary = tr("Grant a folder through the system picker to browse, manage, compress and preview files.", "通过系统文件选择器授权一个文件夹后，即可浏览、管理、压缩与预览文件。"),
                                actionLabel = tr("Choose folder", "选择文件夹"),
                                onAction = { chooseFolder() }
                            )
                        }
                    } else {
                        YHostedFileExplorer(
                            entries = shown.map { entryOf(it) },
                            modifier = Modifier.weight(1f),
                            path = currentPath,
                            onNavigate = { entry -> state.rows.firstOrNull { it.uri().toString() == entry.id }?.let { navigateTo(it, zh) } },
                            onOpen = { entry -> state.rows.firstOrNull { it.uri().toString() == entry.id }?.let { item -> ui.update { it.copy(itemMenu = item) } } },
                            onRefresh = { load(zh) },
                            onDownload = { entry -> state.rows.firstOrNull { it.uri().toString() == entry.id }?.let { item -> ui.update { it.copy(itemMenu = item) } } },
                            onDelete = { entry -> state.rows.firstOrNull { it.uri().toString() == entry.id }?.let { item -> deleteTarget = item } },
                            onRename = { entry -> state.rows.firstOrNull { it.uri().toString() == entry.id }?.let { item -> renameTarget = item } },
                            onCreateFolder = { if (state.treeSelected) newFolderOpen = true },
                            onUpload = null
                        )
                    }
                }
                "tools" -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YHostedSegmented(
                        labels = listOf(tr("File tools", "文件工具"), tr("Dual pane", "双窗格"), tr("Root & volumes", "Root 与加密卷")),
                        selected = toolsPage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { toolsPage = it }
                    )
                    if (toolsPage == 0) {
                    YSection(tr("Folder actions", "文件夹操作")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "nav", tr("Folder actions", "文件夹操作"), if (state.treeSelected) currentPath else tr("Choose a folder first", "请选择文件夹"),
                                    listOf(
                                        YHostedListItem(tr("Up", "返回上级"), tr("Go to parent folder", "回到上一级目录"), icon = "arrow-up", enabled = state.pathDepth > 1),
                                        YHostedListItem(tr("Refresh", "刷新"), tr("Reload current folder", "重新读取当前目录"), icon = "refresh"),
                                        YHostedListItem(tr("Bookmarks", "收藏"), tr("Open or bookmark current folder", "打开或收藏当前文件夹"), icon = "star"),
                                        YHostedListItem(tr("New folder", "新建文件夹"), tr("Create a folder here", "在当前目录创建文件夹"), icon = "add", enabled = state.treeSelected),
                                        YHostedListItem(tr("New file", "新建文件"), tr("Create a file here", "在当前目录创建文件"), icon = "add", enabled = state.treeSelected),
                                        YHostedListItem(tr("Paste", "粘贴"), if (state.pending != null) tr("Move or copy pending item here", "将剪贴板项目移动到当前目录") else tr("Nothing pending", "没有待粘贴项目"), icon = "paste", enabled = state.pending != null && state.treeSelected)
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> goUp(zh)
                                    1 -> load(zh)
                                    2 -> openBookmarks(zh)
                                    3 -> if (state.treeSelected) newFolderOpen = true
                                    4 -> if (state.treeSelected) newFileOpen = true
                                    5 -> if (state.treeSelected && state.pending != null) paste(false, null, zh)
                                }
                            }
                        )
                    }
                    state.pdfPreview?.let { preview ->
                        YSection(tr("Rendered PDF preview", "PDF 渲染预览")) {
                            YSummary(preview.title + " · " + tr("Page ", "第 ") + (preview.page + 1) + "/" + preview.pages)
                            Image(
                                bitmap = preview.bitmap.asImageBitmap(),
                                contentDescription = preview.title,
                                modifier = Modifier.fillMaxWidth().height(480.dp),
                                contentScale = ContentScale.Fit
                            )
                            YHostedActionRow(tr("Previous page", "上一页"), icon = "arrow-up", onClick = { stepPdfPreview(-1, zh) })
                            YHostedActionRow(tr("Next page", "下一页"), icon = "arrow-down", onClick = { stepPdfPreview(1, zh) })
                            YHostedActionRow(tr("Close PDF preview", "关闭 PDF 预览"), icon = "close", onClick = {
                                state.pdfPreview?.bitmap?.recycle()
                                ui.update { it.copy(pdfPreview = null) }
                            })
                        }
                    }
                    YSection(tr("Integrity & advanced tools", "完整性与高级工具")) {
                        YHostedActionRow(tr("Scan watched file integrity", "校验已监视文件完整性"), icon = "search", onClick = { scanIntegrity(context, zh) })
                        YSummary(tr(
                            "Advanced file actions are available from each file's action menu: rendered PDF preview, all checksums, APK analyzer, TAR/GZIP browse & extract, integrity watch, AES-GCM file encryption/decryption and best-effort secure delete.",
                            "在每个文件的操作菜单中可使用高级功能：PDF 渲染预览、全部校验和、APK 分析、TAR/GZIP 浏览与解压、完整性监视、AES-GCM 文件加解密与尽力安全删除。"
                        ))
                    }
                    YSection(tr("File tools", "文件工具")) {
                        YSummary(tr(
                            "Analyze the current folder, detect duplicates, build a cleanup report and batch rename. Scans up to 8000 files; duplicate hashing is capped at 1200 files.",
                            "对当前文件夹执行目录分析、重复文件检测、清理报告与批量重命名。扫描最多 8000 个文件，重复检测最多计算 1200 个文件哈希。"
                        ))
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "analysis", tr("Folder analysis", "目录分析"), tr("Scan the current folder and build reports", "扫描当前文件夹并生成报告"),
                                    listOf(
                                        YHostedListItem(tr("Analyze current folder", "分析当前文件夹"), tr("Count files, sizes and structure", "统计文件、大小与目录结构"), icon = "search"),
                                        YHostedListItem(tr("Detect duplicate files", "检测重复文件"), tr("Find duplicates by hash", "按哈希找出重复文件"), icon = "copy"),
                                        YHostedListItem(tr("Build cleanup report", "生成清理报告"), tr("Produce a copyable cleanup report", "输出可复制清理报告"), icon = "archive"),
                                        YHostedListItem(tr("Media collections (MediaStore)", "媒体集合（MediaStore）"), tr("Photos, videos, audio, downloads, documents and APKs", "图片、视频、音频、下载、文档与 APK"), icon = "image")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                if (tree == null || path.lastOrNull() == null) ui.update { it.copy(status = tr("Choose a folder first", "请先选择文件夹")) }
                                else when (index) {
                                    0 -> analyzeDirectory(context, null, false, false, zh)
                                    1 -> analyzeDirectory(context, null, true, false, zh)
                                    2 -> analyzeDirectory(context, null, false, true, zh)
                                    3 -> mediaCollectionsReport(context, zh)
                                }
                            }
                        )
                    }
                    YSection(tr("Batch rename files in current folder", "批量重命名当前文件夹中的文件")) {
                        YHostedActionRow(tr("Rename prefix (optional)", "重命名前缀（可空）"), icon = "edit", value = renamePrefix.ifBlank { tr("none", "无") }, onClick = { editPrefixOpen = true })
                        YHostedActionRow(tr("Rename suffix (optional)", "重命名后缀（可空）"), icon = "edit", value = renameSuffix.ifBlank { tr("none", "无") }, onClick = { editSuffixOpen = true })
                        YHostedActionRow(tr("Find / replace (optional)", "查找 / 替换（可空）"), icon = "search", value = if (renameFind.isEmpty()) tr("none", "无") else renameFind + " → " + renameReplace, onClick = { editFindOpen = true })
                        YHostedActionRow(tr("Replacement text", "替换文本"), icon = "edit", value = renameReplace.ifBlank { tr("empty", "空") }, onClick = { editReplaceOpen = true })
                        YHostedSwitchRow(tr("Regular expression find/replace", "使用正则表达式查找替换"), renameRegex, { renameRegex = it })
                        YHostedSwitchRow(tr("Use sequential numbering (prefix+index+suffix)", "使用递增编号命名（prefix+序号+suffix）"), renameNumbering, { renameNumbering = it })
                        if (renamePreview.isNotEmpty()) {
                            YSummary(tr("Rename preview", "重命名预览"))
                            YHostedDiffView(renamePreview)
                        }
                        YHostedActionRow(tr("Run batch rename", "执行批量重命名"), icon = "play", tone = YHostedTone.SUCCESS, onClick = {
                            if (tree == null || path.lastOrNull() == null) ui.update { it.copy(status = tr("Choose a folder first", "请先选择文件夹")) }
                            else if (renamePrefix.length > 80 || renameSuffix.length > 80 || renameFind.length > 160 || renameReplace.length > 160 || renamePrefix.contains("/") || renamePrefix.contains("\\") || renameSuffix.contains("/") || renameSuffix.contains("\\") || renameReplace.contains("/") || renameReplace.contains("\\")) {
                                ui.update { it.copy(status = tr("Invalid rename rule", "重命名规则无效")) }
                            } else if (renameRegex && renameFind.isNotEmpty() && runCatching { Regex(renameFind) }.isFailure) {
                                ui.update { it.copy(status = tr("Invalid regular expression", "正则表达式无效")) }
                            } else confirmBatchRename = true
                        })
                    }
                    } else if (toolsPage == 1) {
                    YSection(tr("Dual pane", "双窗格")) {
                        YSummary(tr("Open a second folder pane independently; tap a folder to navigate or a file to copy it into the primary pane's current folder.", "独立打开第二个文件夹窗格；点击文件夹导航，点击文件复制到主窗格当前目录。"))
                        YHostedActionRow(tr("Choose second pane folder", "选择第二窗格文件夹"), icon = "folder", value = if (state.secondSelected) state.secondPathLabel else tr("none", "无"), onClick = { requestSecondTree(context, zh) })
                        if (state.secondSelected) {
                            YHostedActionRow(tr("Second pane up", "第二窗格上一级"), icon = "arrow-up", onClick = { secondGoUp(context, zh) })
                            YHostedActionRow(tr("Refresh second pane", "刷新第二窗格"), icon = "refresh", onClick = { loadSecond(context, zh) })
                            if (state.secondRows.isEmpty()) YHostedEmptyState(title = tr("Second pane is empty", "第二窗格为空"), summary = state.secondPathLabel)
                            else YHostedSectionedList(
                                sections = listOf(
                                    YHostedAccordionSection(
                                        "second", tr("Second pane entries", "第二窗格条目"), state.secondPathLabel,
                                        state.secondRows.map { item -> YHostedListItem((if (item.directory()) "[D] " else "") + item.name(), if (item.directory()) tr("folder", "文件夹") else (item.bytes().toString() + " B"), icon = if (item.directory()) "folder" else "file") }
                                    )
                                ),
                                onItemClick = { _, index -> state.secondRows.getOrNull(index)?.let { secondOpen(context, it, zh) } }
                            )
                        }
                    }
                    } else {
                    YSection(tr("Root modules & encrypted volumes", "Root 模块与加密卷")) {
                        YHostedActionRow(tr("List Root modules (Magisk/KernelSU/APatch)", "列出 Root 模块（Magisk/KernelSU/APatch）"), icon = "layers", onClick = { rootModules(zh) })
                        YHostedActionRow(tr("Enable/disable Root module", "启用/禁用 Root 模块"), icon = "edit", onClick = { rootModulePromptOpen = true })
                        YHostedActionRow(tr("Probe encrypted volumes & tools", "探测加密卷与工具"), icon = "search", onClick = { probeVolumes(zh) })
                        YHostedActionRow(tr("Mount encrypted volume (cipher|mount|password)", "挂载加密卷（密文目录|挂载点|密码）"), icon = "folder", onClick = { mountVolumePromptOpen = true })
                        YHostedActionRow(tr("Unmount encrypted volume", "卸载加密卷"), icon = "close", onClick = { unmountVolumePromptOpen = true })
                    }
                    }

                }
                "remote" -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Network connections (WebDAV / FTP / SFTP / SMB)", "网络连接（WebDAV / FTP / SFTP / SMB）")) {
                        YSummary(tr("Credentials are stored in YFiles plugin config. Requires the internet capability. Tap a connection to browse or delete it.", "连接凭据保存在 YFiles 插件配置中，需要 internet 能力。点击连接可浏览或删除。"))
                        if (state.remoteConnections.isEmpty()) YHostedEmptyState(title = tr("No network connections", "暂无网络连接"), summary = tr("Add a WebDAV, FTP, SFTP or SMB connection", "添加 WebDAV、FTP、SFTP 或 SMB 连接"))
                        else YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "conns", tr("Connections", "连接列表"), tr("Tap to browse", "点击浏览"),
                                    state.remoteConnections.map { c ->
                                        YHostedListItem(c.name, c.protocol.uppercase(Locale.ROOT) + " · " + c.host + (if (c.share.isNotBlank()) "/" + c.share else ""), icon = "folder")
                                    }
                                )
                            ),
                            onItemClick = { _, index -> remoteConnTarget = state.remoteConnections.getOrNull(index) }
                        )
                        YHostedActionRow(tr("Add network connection", "添加网络连接"), icon = "add", onClick = { addConnectionOpen = true })
                    }
                    YSection(tr("Cloud accounts (Google Drive / Dropbox / OneDrive)", "云盘账户（Google Drive / Dropbox / OneDrive）")) {
                        YSummary(tr("Uses an existing OAuth access token. Listing and download are supported; credentials stay in plugin config.", "使用现有 OAuth 访问令牌，支持目录列表与下载；凭据保存在插件配置中。"))
                        if (state.cloudAccounts.isEmpty()) YHostedEmptyState(title = tr("No cloud accounts", "暂无云盘账户"), summary = tr("Add a cloud account with an OAuth token", "使用 OAuth 令牌添加云盘账户"))
                        else YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "clouds", tr("Cloud accounts", "云盘账户"), tr("Tap to browse", "点击浏览"),
                                    state.cloudAccounts.map { a -> YHostedListItem(a.name, a.provider, icon = "folder") }
                                )
                            ),
                            onItemClick = { _, index -> remoteCloudTarget = state.cloudAccounts.getOrNull(index) }
                        )
                        YHostedActionRow(tr("Add cloud account", "添加云盘账户"), icon = "add", onClick = { addCloudOpen = true })
                    }
                }
                "settings" -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Settings overview", "设置概览")) {
                        YSummary(tr("Jump to the page that owns each group; configuration backup and restore are available from the plugin overview.", "跳转到各设置所属页面；配置备份与恢复可在插件概览页操作。"))
                        YHostedActionRow(tr("File display, sorting & filters", "文件显示、排序与筛选"), icon = "folder", summary = tr("Sort order, direction, folders first and hidden files", "排序字段、方向、文件夹优先与隐藏文件"), onClick = { navPage = "files" })
                        YHostedActionRow(tr("Folder actions & file tools", "文件夹操作与文件工具"), icon = "tune", summary = tr("Analyze, duplicates, cleanup report, batch rename, dual pane and Root", "目录分析、重复检测、清理报告、批量重命名、双窗格与 Root"), onClick = { toolsPage = 0; navPage = "tools" })
                        YHostedActionRow(tr("Remote & cloud sources", "远程与云来源"), icon = "link", summary = tr("${state.remoteConnections.size} network connection(s) · ${state.cloudAccounts.size} cloud account(s)", "${state.remoteConnections.size} 个网络连接 · ${state.cloudAccounts.size} 个云账号"), onClick = { navPage = "remote" })
                        YHostedActionRow(tr("LAN sharing & automation", "局域网分享与自动化"), icon = "share", summary = tr("HTTP / FTP server, broadcast automation and external plugins", "HTTP / FTP 服务、广播自动化与外部插件"), onClick = { sharePage = 0; navPage = "share" })
                        YHostedActionRow(tr("System file picker enhancement", "系统文件选择器增强"), icon = "settings", summary = tr("DocumentsUI sort, local-only, multi-select and initial URI", "DocumentsUI 排序、仅本地、多选与初始目录"), onClick = { sharePage = 2; navPage = "share" })
                    }
                    YSection(tr("Defaults & maintenance", "默认与维护")) {
                        YHostedActionRow(tr("Restore default display settings", "恢复默认显示设置"), icon = "restore", tone = YHostedTone.WARNING, onClick = { confirmRestoreDisplay = true })
                    }
                }
                "share" -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YHostedSegmented(
                        labels = listOf(tr("LAN share", "局域网分享"), tr("Automation & plugins", "自动化与插件"), tr("File picker", "选择器增强")),
                        selected = sharePage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { sharePage = it }
                    )
                    if (sharePage == 0) {
                    YSection(tr("LAN sharing (read-only HTTP / FTP server)", "局域网分享（只读 HTTP / FTP 服务）")) {
                        YHostedSwitchRow(tr("Start HTTP server", "启动 HTTP 服务"), shareHttp, { shareHttp = it })
                        YHostedSwitchRow(tr("Start FTP server (anonymous read-only)", "启动 FTP 服务（匿名只读）"), shareFtp, { shareFtp = it })
                        YHostedSwitchRow(tr("Allow LAN access (off = localhost only)", "允许局域网访问（关闭=仅本机）"), shareAllowLan, { shareAllowLan = it })
                        YHostedActionRow(tr("HTTP / FTP ports", "HTTP / FTP 端口"), icon = "edit", value = "$shareHttpPort / $shareFtpPort", onClick = { editSharePortsOpen = true })
                        if (state.shareStatus.isNotBlank()) YSummary(state.shareStatus)
                        YHostedActionRow(tr("Start share server for current folder", "为当前文件夹启动分享"), icon = "play", tone = YHostedTone.SUCCESS, onClick = {
                            val hp = shareHttpPort.trim().toIntOrNull() ?: 8080
                            val fp = shareFtpPort.trim().toIntOrNull() ?: 2121
                            startShare(context, shareHttp, shareFtp, shareAllowLan, hp, fp, zh)
                        })
                        YHostedActionRow(tr("Stop share server", "停止分享服务器"), icon = "close", tone = YHostedTone.DANGER, onClick = { stopShare(zh) })
                    }
                    } else if (sharePage == 1) {
                    YSection(tr("Automation & external plugins API", "自动化与外部插件 API")) {
                        YSummary(tr(
                            "YSuite-compatible broadcast automation actions COPY / MOVE / ARCHIVE / NETWORK_UPLOAD with sources_json, destination_json, name, request_id, callback_action, callback_package. External plugins use the YSuite YFiles AIDL service action " + "com.yagay." + "ysuite.yfiles.PLUGIN and certificate trust approval.",
                            "兼容 YSuite 的广播自动化动作 COPY / MOVE / ARCHIVE / NETWORK_UPLOAD，参数 sources_json、destination_json、name、request_id、callback_action、callback_package。外部插件使用 YSuite YFiles AIDL 服务动作 " + "com.yagay." + "ysuite.yfiles.PLUGIN，并按证书指纹信任审批。"
                        ))
                        YHostedSwitchRow(tr("Enable broadcast automation API", "启用广播自动化 API"), automationEnabled, { automationEnabled = it; saveAutomationEnabled(it, zh) })
                        YHostedActionRow(tr("Show automation API usage", "查看自动化 API 用法"), icon = "info", onClick = {
                            val usage = "Send explicit broadcast to com.yagay.yplugs:\n" +
                                "action: " + "com.yagay." + "ysuite.yfiles.COPY | MOVE | ARCHIVE | NETWORK_UPLOAD\n" +
                                "extras:\n" +
                                "  sources_json=[{\"provider\":\"content\",\"path\":\"content://...\"}]\n" +
                                "  destination_json={\"provider\":\"content\",\"path\":\"content://.../tree/...\"}\n" +
                                "  destination remote: {\"provider\":\"remote\",\"path\":\"<connection name>\"}\n" +
                                "  destination cloud: {\"provider\":\"cloud\",\"path\":\"<account name>\"}\n" +
                                "  name=archive.zip (ARCHIVE)\n" +
                                "  request_id=... callback_action=... callback_package=...\n" +
                                "Result broadcast extras: request_id, success, message, task_id."
                            ui.update { it.copy(reportDialog = (if (zh) "自动化 API 用法" else "Automation API usage") to usage) }
                        })
                        YHostedActionRow(tr("Refresh external YFiles plugins", "刷新外部 YFiles 插件"), icon = "refresh", onClick = { refreshExternalPlugins(context, zh) })
                        if (state.externalPlugins.isNotEmpty()) YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "extplugins", tr("External plugins", "外部插件"), tr("Tap to inspect or change trust", "点击检查或修改信任"),
                                    state.externalPlugins.map { p ->
                                        YHostedListItem(p.label + " · " + p.packageName, (if (p.approved) tr("approved", "已信任") else tr("not approved", "未信任")) + " · " + p.certificateSha256.take(23), icon = "extension")
                                    }
                                )
                            ),
                            onItemClick = { _, index -> state.externalPlugins.getOrNull(index)?.let { pluginChoice = it } }
                        )
                    }
                    } else {
                    if (state.pickerStatus.isNotBlank()) YHostedBanner(text = state.pickerStatus, tone = YHostedTone.INFO)
                    YSection(tr("System file picker enhancement (target apps)", "系统文件选择器增强（目标应用）")) {
                        YHostedBanner(
                            text = tr(
                                "Injects DocumentsUI default sort for listed target apps and adds local-only, multi-select and initial URI extras to OPEN_DOCUMENT / GET_CONTENT / OPEN_DOCUMENT_TREE / CREATE_DOCUMENT intents. Fails open.",
                                "为列出的目标应用注入 DocumentsUI 默认排序，并给 OPEN_DOCUMENT / GET_CONTENT / OPEN_DOCUMENT_TREE / CREATE_DOCUMENT 意图补充仅本地、多选与初始目录。失败保持系统原行为。"
                            ),
                            tone = YHostedTone.INFO
                        )
                        YHostedActionRow(tr("Target packages (comma-separated, include com.android.documentsui)", "目标应用包名（逗号分隔，含 com.android.documentsui）"), icon = "apps", value = pickerTargets.ifBlank { tr("none", "无") }, onClick = { editPickerTargetsOpen = true })
                        YHostedChoiceRow(tr("Sort", "排序"), if (zh) listOf("排序：跟随系统", "按名称", "按日期", "按大小", "按类型") else listOf("Sort: system", "By name", "By date", "By size", "By type"), pickerSortIndex, { pickerSortIndex = it })
                        YHostedChoiceRow(tr("Direction", "方向"), if (zh) listOf("方向：跟随系统", "升序", "降序") else listOf("Direction: system", "Ascending", "Descending"), pickerDirectionIndex, { pickerDirectionIndex = it })
                        YHostedSwitchRow(tr("Local files only (EXTRA_LOCAL_ONLY)", "仅本地文件（EXTRA_LOCAL_ONLY）"), pickerLocalOnly, { pickerLocalOnly = it })
                        YHostedSwitchRow(tr("Allow multiple selection (EXTRA_ALLOW_MULTIPLE)", "允许选择多个文件（EXTRA_ALLOW_MULTIPLE）"), pickerAllowMultiple, { pickerAllowMultiple = it })
                        YHostedActionRow(tr("Initial folder content:// URI (optional)", "初始目录 content:// URI（可留空）"), icon = "edit", value = pickerInitialUri.ifBlank { tr("none", "无") }, onClick = { editPickerInitialUriOpen = true })
                        YSummary(tr("Configuration preview", "配置预览"))
                        YHostedJsonTreeView(
                            JSONObject()
                                .put("targets", pickerTargets)
                                .put("sort", listOf("system", "name", "date", "size", "type")[pickerSortIndex.coerceIn(0, 4)])
                                .put("direction", directionValues[pickerDirectionIndex.coerceIn(0, 2)])
                                .put("localOnly", pickerLocalOnly)
                                .put("allowMultiple", pickerAllowMultiple)
                                .put("initialUri", pickerInitialUri)
                                .toString(2)
                        )
                        YHostedActionRow(tr("Check LSPosed scope", "查询 LSPosed 作用域"), icon = "status", onClick = {
                            fileScope("status", emptyList(), zh)
                        })
                        YHostedActionRow(tr("Request scope for target packages", "为目标包请求作用域"), icon = "shield", onClick = {
                            val packages = pickerTargets.split(Regex("[,;\\s]+")).map { it.trim().substringBefore(':') }.filter { it.isNotEmpty() }.distinct()
                            if (packages.isEmpty()) ui.update { it.copy(pickerStatus = tr("Enter target packages first", "请先填写目标包名")) }
                            else fileScope("request", packages, zh)
                        })
                        YHostedActionRow(tr("Reload target process", "重载目标进程"), icon = "refresh", onClick = {
                            fileScope("reload", emptyList(), zh)
                        })
                        YHostedActionRow(tr("Save picker enhancement", "保存选择器增强配置"), icon = "save", tone = YHostedTone.SUCCESS, onClick = {
                            if (pickerTargets.length > 1024 || !Regex("[A-Za-z0-9_.,;:\\s]*").matches(pickerTargets)) {
                                ui.update { it.copy(pickerStatus = tr("Invalid target packages", "目标包名无效")) }
                            } else {
                                val uri = pickerInitialUri.trim()
                                if (uri.isNotEmpty() && !(uri.startsWith("content://") && uri.length <= 2048)) {
                                    ui.update { it.copy(pickerStatus = tr("Initial URI must be content://", "初始目录必须是 content:// URI")) }
                                } else {
                                    val changes = LinkedHashMap<String, Any>()
                                    changes["targets"] = pickerTargets.trim()
                                    changes["sort"] = listOf("system", "name", "date", "size", "type")[pickerSortIndex]
                                    changes["direction"] = directionValues[pickerDirectionIndex]
                                    changes["localOnly"] = pickerLocalOnly
                                    changes["allowMultiple"] = pickerAllowMultiple
                                    changes["initialUri"] = uri
                                    val scope = worker
                                    val store = config
                                    if (scope == null || store == null) {
                                        ui.update { it.copy(pickerStatus = tr("Busy", "任务繁忙")) }
                                    } else try {
                                        scope.submit {
                                            try {
                                                val cur = store.refresh()
                                                if (store.patch(cur.revision(), changes) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                                                if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yfiles", YHostedTargetContext.REFRESH_TOPIC, "changed")
                                                ui.update { it.copy(pickerStatus = if (zh) "已保存；请在 YPlugs 检查作用域并重启目标进程" else "Saved; check scope and restart target process") }
                                            } catch (_: Exception) { ui.update { it.copy(pickerStatus = if (zh) "保存失败" else "Save failed") } }
                                            null
                                        }
                                    } catch (_: RuntimeException) { ui.update { it.copy(pickerStatus = tr("Busy", "任务繁忙")) } }
                                }
                            }
                        })
                    }
                    }
                }
                else -> Unit

            }
        }

        if (state.itemMenu != null) {
            val item = state.itemMenu!!
            val isDir = item.directory()
            val isZip = !isDir && ("application/zip" == item.mime() || item.name().lowercase(Locale.ROOT).endsWith(".zip"))
            val actions = ArrayList<YHostedAction>()
            actions.add(YHostedAction(if (isDir) tr("Open folder", "打开文件夹") else tr("Open", "打开"), null, YHostedTone.ACCENT, true, Runnable {
                ui.update { it.copy(itemMenu = null) }
                openItem(context, item, zh)
            }))
            if (item.supports(DocumentsContract.Document.FLAG_SUPPORTS_RENAME)) actions.add(YHostedAction(tr("Rename", "重命名"), null, YHostedTone.ACCENT, true, Runnable {
                ui.update { it.copy(itemMenu = null) }
                renameTarget = item
            }))
            if (item.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE)) actions.add(YHostedAction(tr("Delete", "删除"), null, YHostedTone.DANGER, true, Runnable {
                ui.update { it.copy(itemMenu = null) }
                deleteTarget = item
            }))
            actions.add(YHostedAction(tr("Copy", "复制"), null, YHostedTone.ACCENT, true, Runnable {
                val t = tree; val parent = path.lastOrNull()
                ui.update { it.copy(itemMenu = null) }
                if (t != null && parent != null) {
                    pending = Transfer(t, parent, item, false)
                    ui.update { it.copy(pending = pending, status = tr("Open the destination folder and tap Paste", "请打开目标文件夹后粘贴")) }
                }
            }))
            if (item.supports(DocumentsContract.Document.FLAG_SUPPORTS_MOVE) || item.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE)) {
                actions.add(YHostedAction(tr("Move", "移动"), null, YHostedTone.ACCENT, true, Runnable {
                    val t = tree; val parent = path.lastOrNull()
                    ui.update { it.copy(itemMenu = null) }
                    if (t != null && parent != null) {
                        pending = Transfer(t, parent, item, true)
                        ui.update { it.copy(pending = pending, status = tr("Open the destination folder and tap Paste", "请打开目标文件夹后粘贴")) }
                    }
                }))
            }
            actions.add(YHostedAction(tr("Compress to ZIP", "压缩为 ZIP"), null, YHostedTone.ACCENT, true, Runnable {
                ui.update { it.copy(itemMenu = null) }
                val parent = path.lastOrNull()
                if (parent != null) mutate(zh) { createZip(context, tree!!, parent, item) }
            }))
            if (!isDir) {
                actions.add(YHostedAction(tr("SHA-256", "SHA-256 校验"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    showSha256(context, item, zh)
                }))
                actions.add(YHostedAction(tr("All checksums", "全部校验和"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    showChecksums(context, item, zh)
                }))
                val lowerName = item.name().lowercase(Locale.ROOT)
                if (lowerName.endsWith(".pdf") || item.mime() == "application/pdf") {
                    actions.add(YHostedAction(tr("Rendered PDF preview", "PDF 渲染预览"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        openPdfPreview(context, item, zh)
                    }))
                }
                if (lowerName.endsWith(".apk")) {
                    actions.add(YHostedAction(tr("APK analyzer", "APK 分析"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        analyzeApk(context, item, zh)
                    }))
                }
                if (lowerName.endsWith(".7z") || lowerName.endsWith(".rar")) {
                    actions.add(YHostedAction(tr("Browse 7z/RAR archive", "浏览 7Z/RAR 压缩包"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        browseExtraArchive(context, item, zh)
                    }))
                    actions.add(YHostedAction(tr("Extract 7z/RAR archive", "解压 7Z/RAR 压缩包"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        extractExtraArchive(context, item, zh)
                    }))
                }
                if (lowerName.endsWith(".tar") || lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz")) {
                    actions.add(YHostedAction(tr("Browse TAR/GZIP", "浏览 TAR/GZIP"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        openTarArchive(context, item, zh)
                    }))
                    actions.add(YHostedAction(tr("Extract TAR/GZIP", "解压 TAR/GZIP"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        extractTar(context, item, zh)
                    }))
                }
                actions.add(YHostedAction(tr("Watch integrity", "监视完整性"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    watchIntegrity(context, item, zh)
                }))
                if (lowerName.endsWith(".yenc")) {
                    actions.add(YHostedAction(tr("Decrypt file", "解密文件"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        decryptTarget = item
                    }))
                } else {
                    actions.add(YHostedAction(tr("Encrypt file", "加密文件"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(itemMenu = null) }
                        encryptTarget = item
                    }))
                }
                actions.add(YHostedAction(tr("Upload to remote / cloud", "上传到远程 / 云盘"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    uploadTarget = item
                }))
                if (services?.capabilityGranted("root") == true) actions.add(YHostedAction(tr("Change permissions (root chmod)", "修改权限（Root chmod）"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    chmodTarget = item
                }))
                actions.add(YHostedAction(tr("Best-effort secure delete", "尽力安全删除"), null, YHostedTone.DANGER, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    secureDeleteTarget = item
                }))
                actions.add(YHostedAction(tr("Text preview", "文本预览"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    showTextPreview(context, item, false, zh)
                }))
                if (item.bytes() in 0..(128 * 1024)) actions.add(YHostedAction(tr("Edit text", "编辑文本"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    showTextPreview(context, item, true, zh)
                }))
                actions.add(YHostedAction(tr("Hex preview", "十六进制预览"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    showHexPreview(context, item, zh)
                }))
            }
            if (isZip) {
                actions.add(YHostedAction(tr("Browse ZIP", "浏览 ZIP"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    browseZip(context, item, zh)
                }))
                actions.add(YHostedAction(tr("Extract ZIP", "解压 ZIP"), null, YHostedTone.ACCENT, true, Runnable {
                    ui.update { it.copy(itemMenu = null) }
                    val parent = path.lastOrNull()
                    if (parent != null) mutate(zh) { extractZip(context, tree!!, parent, item) }
                }))
            }
            actions.add(YHostedAction(tr("Properties", "属性"), null, YHostedTone.ACCENT, true, Runnable {
                ui.update { it.copy(itemMenu = null, propsDialog = item.name() to propertiesText(item, zh)) }
            }))
            YHostedActionSheet(item.name(), actions, onDismiss = { ui.update { it.copy(itemMenu = null) } })
        }

        if (newFolderOpen) {
            YHostedPromptDialog(
                title = tr("New folder", "新建文件夹"),
                hint = tr("Folder name", "文件夹名称"),
                onSave = { name ->
                    newFolderOpen = false
                    val parent = path.lastOrNull()
                    if (parent != null) mutate(zh) { fs -> fs.createDirectory(parent, name) }
                },
                onDismiss = { newFolderOpen = false }
            )
        }
        if (newFileOpen) {
            YHostedPromptDialog(
                title = tr("New file", "新建文件"),
                hint = tr("File name (e.g. notes.txt)", "文件名（如 notes.txt）"),
                validator = { name ->
                    if (name.isEmpty() || name.contains("/") || name.contains("\\") || name == "." || name == ".." || name.length > 120) tr("Invalid file name", "文件名无效") else null
                },
                onSave = { name ->
                    newFileOpen = false
                    val parent = path.lastOrNull()
                    if (parent != null) createFile(context, parent, name, zh)
                },
                onDismiss = { newFileOpen = false }
            )
        }
        renameTarget?.let { item ->
            YHostedPromptDialog(
                title = tr("Rename", "重命名"),
                initial = item.name(),
                hint = tr("New name", "新名称"),
                onSave = { name ->
                    renameTarget = null
                    mutate(zh) { fs -> fs.rename(item, name) }
                },
                onDismiss = { renameTarget = null }
            )
        }
        deleteTarget?.let { item ->
            YHostedConfirmDialog(
                title = tr("Confirm deletion", "确认删除"),
                message = item.name() + "\n" + tr("Folder contents may also be deleted.", "文件夹中的内容也可能被删除。"),
                danger = true,
                onConfirm = {
                    deleteTarget = null
                    mutate(zh) { fs -> fs.delete(item) }
                },
                onDismiss = { deleteTarget = null }
            )
        }
        if (state.bookmarksOpen) {
            val canBookmark = tree != null && path.isNotEmpty()
            val labels = state.bookmarks.map { it.label } + (if (canBookmark) listOf(tr("Bookmark current folder", "收藏当前文件夹")) else emptyList())
            YHostedChoiceDialog(
                title = tr("Bookmarks", "收藏"),
                labels = labels,
                selected = -1,
                onSelect = { index ->
                    val selected = state.bookmarks.getOrNull(index)
                    ui.update { it.copy(bookmarksOpen = false) }
                    if (selected != null) ui.update { it.copy(bookmarkSelected = selected) }
                    else saveCurrentBookmark(zh)
                },
                onDismiss = { ui.update { it.copy(bookmarksOpen = false) } }
            )
        }
        state.bookmarkSelected?.let { bookmark ->
            YHostedActionSheet(
                title = bookmark.label,
                items = listOf(
                    YHostedAction(tr("Open", "打开"), null, YHostedTone.ACCENT, true, Runnable {
                        ui.update { it.copy(bookmarkSelected = null) }
                        openLocation(Uri.parse(bookmark.tree), bookmark.path.map { Uri.parse(it) }, zh)
                    }),
                    YHostedAction(tr("Remove bookmark", "移除收藏"), null, YHostedTone.DANGER, true, Runnable {
                        ui.update { it.copy(bookmarkSelected = null) }
                        saveBookmark(null, bookmark.document, zh)
                    })
                ),
                onDismiss = { ui.update { it.copy(bookmarkSelected = null) } }
            )
        }
        state.conflict?.let { conflict ->
            val actions = ArrayList<YHostedAction>()
            actions.add(YHostedAction(tr("Keep both", "保留两者"), null, YHostedTone.ACCENT, true, Runnable {
                ui.update { it.copy(conflict = null) }
                paste(true, null, zh)
            }))
            actions.add(YHostedAction(tr("Skip", "跳过"), null, YHostedTone.ACCENT, true, Runnable {
                pending = null
                ui.update { it.copy(conflict = null, pending = null) }
            }))
            if (conflict.replaceable != null) {
                actions.add(YHostedAction(tr("Replace", "替换"), null, YHostedTone.DANGER, true, Runnable {
                    ui.update { it.copy(confirmReplace = true) }
                }))
            }
            YHostedActionSheet(tr("Name conflict", "同名冲突") + " · " + conflict.itemName, actions, onDismiss = { ui.update { it.copy(conflict = null) } })
        }
        if (state.confirmReplace) {
            val replaceable = state.conflict?.replaceable
            YHostedConfirmDialog(
                title = tr("Confirm replacement", "确认替换"),
                message = state.conflict?.itemName ?: "",
                danger = true,
                onConfirm = {
                    ui.update { it.copy(confirmReplace = false, conflict = null) }
                    if (replaceable != null) paste(false, replaceable, zh)
                },
                onDismiss = { ui.update { it.copy(confirmReplace = false) } }
            )
        }
        state.shaDialog?.let { (title, digest) ->
            YHostedResultPanel(
                title = title,
                message = "SHA-256\n$digest",
                onDismiss = { ui.update { it.copy(shaDialog = null) } },
                actions = listOf(YHostedAction(tr("Copy", "复制"), null, YHostedTone.ACCENT, true, Runnable {
                    try { pluginHost.writeClipboard("YFiles SHA-256", digest) } catch (_: SecurityException) { }
                    ui.update { it.copy(status = tr("Copied", "已复制")) }
                }))
            )
        }
        state.hexDialog?.let { (title, hex) ->
            val preview = if (hex.length > 1200) hex.substring(0, 1200) + "…" else hex
            YHostedResultPanel(
                title = title,
                message = tr("First 4096 bytes:", "前 4096 字节：") + "\n" + preview,
                onDismiss = { ui.update { it.copy(hexDialog = null) } },
                actions = listOf(YHostedAction(tr("Copy", "复制"), null, YHostedTone.ACCENT, true, Runnable {
                    try { pluginHost.writeClipboard(title, hex) } catch (_: SecurityException) { }
                    ui.update { it.copy(status = tr("Hex copied", "十六进制已复制")) }
                }))
            )
        }
        state.textDialog?.let { dialog ->
            val title = if (dialog.editable) tr("Edit text", "编辑文本") else dialog.item.name()
            val initialText = (if (dialog.truncated) (if (dialog.editable) (if (zh) "[文件较大，仅显示前 128 KiB]\n" else "[Large file; showing first 128 KiB]\n") else (if (zh) "[仅预览前 128 KiB]\n" else "[Preview limited to first 128 KiB]\n")) else "") + dialog.text
            YHostedCodeEditor(
                title = title,
                initial = initialText,
                onSave = { text -> saveText(context, dialog.item, text, zh) },
                onDismiss = { ui.update { it.copy(textDialog = null) } },
                readOnly = !dialog.editable
            )
        }
        state.reportDialog?.let { (title, report) ->
            val preview = if (report.length > 1800) report.substring(0, 1800) + "…" else report
            YHostedResultPanel(
                title = title,
                message = preview,
                onDismiss = { ui.update { it.copy(reportDialog = null) } },
                actions = listOf(YHostedAction(tr("Copy report", "复制报告"), null, YHostedTone.ACCENT, true, Runnable {
                    try { pluginHost.writeClipboard("YFiles report", report) } catch (_: SecurityException) { }
                    ui.update { it.copy(status = tr("Report copied", "报告已复制")) }
                }))
            )
        }
        state.propsDialog?.let { (title, message) ->
            YHostedResultPanel(
                title = title,
                message = message,
                onDismiss = { ui.update { it.copy(propsDialog = null) } },
                actions = listOf(YHostedAction(tr("Copy", "复制信息"), null, YHostedTone.ACCENT, true, Runnable {
                    try { pluginHost.writeClipboard("YFiles", message) } catch (_: SecurityException) { }
                    ui.update { it.copy(status = tr("File info copied", "已复制文件信息")) }
                }))
            )
        }
        state.zip?.let { zip ->
            val labels = ArrayList<String>()
            if (zip.canUp) labels.add(tr("↑ Up", "↑ 上一级"))
            for (row in zip.rows) {
                labels.add(if (row.directory) row.name + "/" else row.name + (if (row.size < 0) "" else "  ·  ${row.size} B"))
            }
            YHostedChoiceDialog(
                title = if (zip.folderPath.isEmpty()) zip.archiveName else zip.folderPath,
                labels = labels,
                selected = -1,
                onSelect = { index ->
                    val offset = if (zip.canUp) 1 else 0
                    if (zip.canUp && index == 0) openZipFolder(zip.parentPath)
                    else {
                        val row = zip.rows.getOrNull(index - offset)
                        if (row != null) {
                            if (row.directory) openZipFolder(row.path) else ui.update { it.copy(zipDetail = row) }
                        }
                    }
                },
                onDismiss = { closeZip() }
            )
        }
        state.zipDetail?.let { row ->
            YHostedResultPanel(
                title = row.name,
                message = row.path + (if (row.size < 0) "" else "\n${row.size} B"),
                onDismiss = { ui.update { it.copy(zipDetail = null) } }
            )
        }
        state.tar?.let { tar ->
            val labels = tar.rows.map { row -> if (row.directory) row.name + "/" else row.name + "  ·  " + row.size + " B" }
            YHostedChoiceDialog(
                title = tar.archiveName,
                labels = labels,
                selected = -1,
                onSelect = { index ->
                    val row = tar.rows.getOrNull(index)
                    ui.update { it.copy(tar = null) }
                    if (row != null) ui.update { it.copy(tarDetail = row) }
                },
                onDismiss = { ui.update { it.copy(tar = null) } }
            )
        }
        state.tarDetail?.let { row ->
            YHostedResultPanel(
                title = row.name,
                message = row.path + (if (row.directory) "/" else "\n" + row.size + " B"),
                onDismiss = { ui.update { it.copy(tarDetail = null) } }
            )
        }
        encryptTarget?.let { item ->
            YHostedPromptDialog(
                title = tr("Encrypt file (AES-GCM)", "加密文件（AES-GCM）"),
                hint = tr("Password (min 6 chars)", "密码（至少 6 位）"),
                onSave = { password ->
                    encryptTarget = null
                    encryptFile(context, item, password, zh)
                },
                onDismiss = { encryptTarget = null }
            )
        }
        decryptTarget?.let { item ->
            YHostedPromptDialog(
                title = tr("Decrypt file", "解密文件"),
                hint = tr("Password", "密码"),
                onSave = { password ->
                    decryptTarget = null
                    decryptFile(context, item, password, zh)
                },
                onDismiss = { decryptTarget = null }
            )
        }
        secureDeleteTarget?.let { item ->
            YHostedConfirmDialog(
                title = tr("Best-effort secure delete?", "尽力安全删除？"),
                message = item.name() + "\n" + tr("Overwrites the file with random bytes before deletion where the provider allows it. Flash storage wear-leveling means this is best-effort, not a guarantee.", "在提供方允许时先写入随机字节再删除。由于闪存磨损均衡，这只是尽力而为，不能保证彻底擦除。"),
                danger = true,
                onConfirm = {
                    secureDeleteTarget = null
                    secureDelete(context, item, zh)
                },
                onDismiss = { secureDeleteTarget = null }
            )
        }
        if (confirmBatchRename) {
            YHostedConfirmDialog(
                title = tr("Confirm batch rename", "确认批量重命名"),
                message = tr("Renames renamable files in the current folder and skips conflicts.", "将重命名当前文件夹中支持重命名的文件，跳过名称冲突。"),
                onConfirm = {
                    confirmBatchRename = false
                    val parent = path.lastOrNull()
                    if (parent != null) batchRename(context, parent, renamePrefix.trim(), renameSuffix.trim(), renameNumbering,
                        renameFind, renameReplace, renameRegex, zh)
                },
                onDismiss = { confirmBatchRename = false }
            )
        }
        if (addConnectionOpen) {
            YHostedFormDialog(
                title = tr("Add network connection", "添加网络连接"),
                fields = listOf(
                    YHostedFormField("name", tr("Display name", "显示名称"), ""),
                    YHostedFormField("protocol", tr("Protocol (webdav/ftp/sftp/smb)", "协议 (webdav/ftp/sftp/smb)"), "webdav"),
                    YHostedFormField("host", tr("Host or WebDAV URL", "主机或 WebDAV URL"), ""),
                    YHostedFormField("port", tr("Port", "端口"), "0"),
                    YHostedFormField("username", tr("Username", "用户名"), ""),
                    YHostedFormField("password", tr("Password / Bearer token", "密码 / Bearer 令牌"), ""),
                    YHostedFormField("share", tr("SMB share (SMB only)", "SMB 共享名（仅 SMB）"), ""),
                    YHostedFormField("path", tr("Initial path", "初始路径"), ""),
                    YHostedFormField("keyPath", tr("SFTP private key path (optional)", "SFTP 私钥路径（可空）"), ""),
                    YHostedFormField("passphrase", tr("SFTP key passphrase (optional)", "SFTP 私钥口令（可空）"), ""),
                    YHostedFormField("tls", tr("FTP explicit TLS (true/false)", "FTP 显式 TLS (true/false)"), "false")
                ),
                onSave = { values -> addConnectionOpen = false; addConnection(values, zh) },
                onDismiss = { addConnectionOpen = false }
            )
        }
        if (addCloudOpen) {
            YHostedFormDialog(
                title = tr("Add cloud account", "添加云盘账户"),
                fields = listOf(
                    YHostedFormField("name", tr("Display name", "显示名称"), ""),
                    YHostedFormField("provider", tr("Provider (google/dropbox/onedrive)", "服务商 (google/dropbox/onedrive)"), "google"),
                    YHostedFormField("token", tr("OAuth access token", "OAuth 访问令牌"), "")
                ),
                onSave = { values -> addCloudOpen = false; addCloud(values, zh) },
                onDismiss = { addCloudOpen = false }
            )
        }
        remoteConnTarget?.let { conn ->
            val actions = listOf(
                YHostedAction(tr("Browse", "浏览"), null, YHostedTone.ACCENT, true, Runnable {
                    remoteConnTarget = null
                    val start = conn.path.ifBlank { if (conn.protocol == "webdav") "" else if (conn.protocol == "smb") "" else "/" }
                    browseRemote(conn, start, zh)
                }),
                YHostedAction(tr("Delete connection", "删除连接"), null, YHostedTone.DANGER, true, Runnable {
                    remoteConnTarget = null
                    deleteConnection(conn.id, zh)
                })
            )
            YHostedActionSheet(conn.name, actions, onDismiss = { remoteConnTarget = null })
        }
        remoteCloudTarget?.let { account ->
            val actions = listOf(
                YHostedAction(tr("Browse", "浏览"), null, YHostedTone.ACCENT, true, Runnable {
                    remoteCloudTarget = null
                    browseCloud(account, if (account.provider == "google") "root" else "", zh)
                }),
                YHostedAction(tr("Delete account", "删除账户"), null, YHostedTone.DANGER, true, Runnable {
                    remoteCloudTarget = null
                    deleteCloud(account.id, zh)
                })
            )
            YHostedActionSheet(account.name, actions, onDismiss = { remoteCloudTarget = null })
        }
        if (state.remoteEntries.isNotEmpty() || state.remoteTitle.isNotBlank()) {
            val cloud = state.remoteCloud
            val conn = state.remoteConnections.firstOrNull { it.name == state.remoteTitle }
            val account = state.cloudAccounts.firstOrNull { it.name == state.remoteTitle }
            val labels = ArrayList<String>()
            val parent = if (cloud) {
                val current = state.remotePath.trimEnd('/')
                if (current.isEmpty() || current == "root") current else current.substringBeforeLast('/', "")
            } else if (conn != null) remoteParent(conn, state.remotePath) else state.remotePath
            val canUp = parent != state.remotePath
            if (canUp) labels.add("..")
            for (entry in state.remoteEntries) labels.add(if (entry.directory) entry.name + "/" else entry.name + " · " + entry.bytes + " B")
            if (labels.isEmpty()) labels.add(tr("(empty)", "（空）"))
            YHostedChoiceDialog(
                title = state.remoteTitle + " · " + state.remotePath,
                labels = labels,
                selected = -1,
                onSelect = { index ->
                    val offset = if (canUp) 1 else 0
                    if (canUp && index == 0) {
                        if (cloud && account != null) browseCloud(account, parent, zh)
                        else if (!cloud && conn != null) browseRemote(conn, parent, zh)
                    } else {
                        val entry = state.remoteEntries.getOrNull(index - offset)
                        if (entry != null) {
                            if (entry.directory) {
                                if (cloud && account != null) browseCloud(account, entry.path, zh)
                                else if (!cloud && conn != null) browseRemote(conn, entry.path, zh)
                            } else downloadRemoteEntry(entry, cloud, zh)
                        }
                    }
                },
                onDismiss = { ui.update { it.copy(remoteEntries = emptyList(), remoteTitle = "", remotePath = "") } }
            )
        }
        if (editSharePortsOpen) {
            YHostedPromptDialog(
                title = tr("HTTP,FTP ports", "HTTP,FTP 端口"),
                initial = "$shareHttpPort,$shareFtpPort",
                hint = "8080,2121",
                onSave = { value ->
                    val parts = value.split(',').map { it.trim() }
                    val hp = parts.getOrNull(0)?.toIntOrNull()
                    val fp = parts.getOrNull(1)?.toIntOrNull()
                    if (hp != null && fp != null && hp in 1024..65535 && fp in 1024..65535) {
                        shareHttpPort = hp.toString(); shareFtpPort = fp.toString()
                        shareHttp = true; shareFtp = true
                        patchConfigValues(mapOf("shareHttpPort" to hp, "shareFtpPort" to fp, "shareAllowLan" to shareAllowLan), zh, tr("Share ports saved", "分享端口已保存"))
                    } else ui.update { it.copy(status = tr("Ports must be 1024-65535", "端口需为 1024–65535")) }
                    editSharePortsOpen = false
                },
                onDismiss = { editSharePortsOpen = false }
            )
        }
        if (rootModulePromptOpen) {
            YHostedPromptDialog(
                title = tr("Module and state (name:enable or name:disable)", "模块与状态（名称:enable 或 名称:disable）"),
                hint = "module_id:disable",
                onSave = { value ->
                    val parts = value.split(':', limit = 2)
                    val name = parts.getOrNull(0)?.trim().orEmpty()
                    val enable = parts.getOrNull(1)?.trim().equals("enable", true)
                    if (name.isNotEmpty()) toggleRootModule(name, enable, zh) else ui.update { it.copy(status = tr("Invalid module", "模块名无效")) }
                    rootModulePromptOpen = false
                },
                onDismiss = { rootModulePromptOpen = false }
            )
        }
        pluginChoice?.let { info ->
            val approved = info.approved
            YHostedChoiceDialog(
                title = info.label + " · " + info.packageName,
                labels = listOf(tr("Inspect plugin (AIDL protocol)", "检查插件（AIDL 协议）"), if (approved) tr("Revoke trust", "撤销信任") else tr("Approve plugin", "信任插件")),
                selected = -1,
                onSelect = { index ->
                    pluginChoice = null
                    if (index == 0) inspectExternalPlugin(context, info, zh)
                    else setExternalPluginTrust(info, !approved, zh)
                },
                onDismiss = { pluginChoice = null }
            )
        }
        if (mountVolumePromptOpen) {
            YHostedPromptDialog(
                title = tr("Cipher dir|Mount dir|Password", "密文目录|挂载点|密码"),
                hint = "/sdcard/cipher|/sdcard/mnt|password",
                onSave = { value ->
                    val parts = value.split('|', limit = 3)
                    val cipher = parts.getOrNull(0).orEmpty()
                    val mount = parts.getOrNull(1).orEmpty()
                    val password = parts.getOrNull(2).orEmpty()
                    if (cipher.isNotBlank() && mount.isNotBlank() && password.isNotEmpty()) mountEncryptedVolume(cipher, mount, password, zh)
                    else ui.update { it.copy(status = tr("Invalid volume input", "加密卷输入无效")) }
                    mountVolumePromptOpen = false
                },
                onDismiss = { mountVolumePromptOpen = false }
            )
        }
        if (unmountVolumePromptOpen) {
            YHostedPromptDialog(
                title = tr("Mount point to unmount", "要卸载的挂载点"),
                hint = "/sdcard/mnt",
                onSave = { value ->
                    if (value.trim().isNotBlank()) unmountEncryptedVolume(value, zh)
                    unmountVolumePromptOpen = false
                },
                onDismiss = { unmountVolumePromptOpen = false }
            )
        }
        uploadTarget?.let { item ->
            val labels = ArrayList<String>()
            for (conn in state.remoteConnections) labels.add(tr("Remote: ", "远程：") + conn.name)
            for (account in state.cloudAccounts) labels.add(tr("Cloud: ", "云盘：") + account.name)
            if (labels.isEmpty()) {
                YHostedResultPanel(
                    title = tr("No upload targets", "没有上传目标"),
                    message = tr("Add a network connection or cloud account first.", "请先添加网络连接或云盘账户。"),
                    onDismiss = { uploadTarget = null }
                )
            } else {
                YHostedChoiceDialog(
                    title = tr("Upload ", "上传 ") + item.name(),
                    labels = labels,
                    selected = -1,
                    onSelect = { index ->
                        val target = uploadTarget
                        uploadTarget = null
                        if (target != null) {
                            val conns = state.remoteConnections
                            if (index < conns.size) uploadItemToRemote(context, target, conns[index], zh)
                            else state.cloudAccounts.getOrNull(index - conns.size)?.let { uploadItemToCloud(context, target, it, zh) }
                        }
                    },
                    onDismiss = { uploadTarget = null }
                )
            }
        }
        if (editPickerTargetsOpen) {
            YHostedPromptDialog(
                title = tr("Target packages", "目标应用包名"),
                initial = pickerTargets,
                hint = tr("comma-separated", "逗号分隔"),
                onSave = { pickerTargets = it; editPickerTargetsOpen = false },
                onDismiss = { editPickerTargetsOpen = false }
            )
        }
        if (editPrefixOpen) {
            YHostedPromptDialog(
                title = tr("Rename prefix (optional)", "重命名前缀（可空）"),
                initial = renamePrefix,
                onSave = { renamePrefix = it; editPrefixOpen = false },
                onDismiss = { editPrefixOpen = false }
            )
        }
        if (editSuffixOpen) {
            YHostedPromptDialog(
                title = tr("Rename suffix (optional)", "重命名后缀（可空）"),
                initial = renameSuffix,
                onSave = { renameSuffix = it; editSuffixOpen = false },
                onDismiss = { editSuffixOpen = false }
            )
        }
        if (editFindOpen) {
            YHostedPromptDialog(
                title = tr("Find text or regex (optional)", "查找文本或正则（可空）"),
                initial = renameFind,
                onSave = { renameFind = it; editFindOpen = false },
                onDismiss = { editFindOpen = false }
            )
        }
        if (editReplaceOpen) {
            YHostedPromptDialog(
                title = tr("Replacement text", "替换文本"),
                initial = renameReplace,
                onSave = { renameReplace = it; editReplaceOpen = false },
                onDismiss = { editReplaceOpen = false }
            )
        }
        if (confirmRestoreDisplay) {
            YHostedConfirmDialog(
                title = tr("Restore default display settings?", "恢复默认显示设置？"),
                message = tr("This resets sort order, direction, folders-first and hidden-file visibility for the file browser.", "将重置文件浏览器的排序字段、方向、文件夹优先与隐藏文件显示。"),
                danger = true,
                onConfirm = {
                    confirmRestoreDisplay = false
                    sortIndex = 0
                    directionIndex = 0
                    foldersFirst = true
                    hideHidden = false
                },
                onDismiss = { confirmRestoreDisplay = false }
            )
        }
        chmodTarget?.let { item ->
            YHostedPromptDialog(
                title = tr("chmod mode for ", "修改权限模式：") + item.name(),
                initial = "644",
                hint = tr("644 / 755 / 600", "644 / 755 / 600"),
                validator = { raw -> if (!Regex("[0-7]{3,4}").matches(raw.trim())) tr("Mode must be 3-4 octal digits", "模式需为 3-4 位八进制数字") else null },
                onSave = { mode ->
                    chmodTarget = null
                    chmodItem(context, item, mode.trim(), zh)
                },
                onDismiss = { chmodTarget = null }
            )
        }
        if (editPickerInitialUriOpen) {
            YHostedPromptDialog(
                title = tr("Initial folder content:// URI", "初始目录 content:// URI"),
                initial = pickerInitialUri,
                hint = "content://...",
                onSave = { pickerInitialUri = it; editPickerInitialUriOpen = false },
                onDismiss = { editPickerInitialUriOpen = false }
            )
        }
    }

    companion object {
        private const val ARCHIVE_BYTE_LIMIT = 4L * 1024 * 1024 * 1024

        @JvmStatic
        @Throws(IOException::class)
        fun zipPath(name: String, directory: Boolean): List<String> {
            val relative = if (directory && name.endsWith("/")) name.substring(0, name.length - 1) else name
            if (relative.length > 4096) throw IOException("Archive path too long")
            val parts = relative.split("/").toTypedArray()
            if (parts.size > 64) throw IOException("Archive path too deep")
            for (part in parts) {
                if (part.isEmpty() || part == "." || part == ".." || part.contains('\\') || part.contains(':') || part.any { Character.isISOControl(it) } || part.length > 255 || part != part.trim()) {
                    throw IOException("Unsupported archive entry name")
                }
            }
            return parts.toList()
        }
    }
}
