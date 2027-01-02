package com.yagay.yplugins.yfiles

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.yagay.common.services.hosted.YHostedDocumentTree
import com.yagay.common.services.hosted.YHostedFtp
import com.yagay.common.services.hosted.YHostedSftp
import com.yagay.common.services.hosted.YHostedSmb
import com.yagay.common.services.hosted.YHostedWebDav
import com.yagay.common.services.hosted.YHostedServices
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class RemoteConnection(
    val id: String,
    val name: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val share: String,
    val path: String,
    val keyPath: String,
    val passphrase: String,
    val tls: Boolean
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("protocol", protocol)
        .put("host", host).put("port", port).put("username", username).put("password", password)
        .put("share", share).put("path", path).put("keyPath", keyPath).put("passphrase", passphrase).put("tls", tls)

    companion object {
        fun fromJson(obj: JSONObject): RemoteConnection? {
            val id = obj.optString("id")
            val host = obj.optString("host")
            if (id.isBlank() || host.isBlank()) return null
            return RemoteConnection(
                id, obj.optString("name", host), obj.optString("protocol", "webdav").lowercase(Locale.ROOT),
                host.trim(), obj.optInt("port", defaultPort(obj.optString("protocol", "webdav"))),
                obj.optString("username"), obj.optString("password"), obj.optString("share"),
                obj.optString("path"), obj.optString("keyPath"), obj.optString("passphrase"), obj.optBoolean("tls", false)
            )
        }

        fun defaultPort(protocol: String): Int = when (protocol.lowercase(Locale.ROOT)) {
            "ftp" -> 21
            "sftp" -> 22
            "smb" -> 445
            else -> 443
        }

        fun decode(raw: String): List<RemoteConnection> {
            val out = ArrayList<RemoteConnection>()
            try {
                val array = JSONArray(raw.ifBlank { "[]" })
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    fromJson(obj)?.let { out.add(it) }
                }
            } catch (_: Exception) { }
            return out
        }

        fun encode(list: List<RemoteConnection>): String {
            val array = JSONArray()
            for (item in list) array.put(item.toJson())
            return array.toString()
        }
    }
}


data class CloudAccount(val id: String, val name: String, val provider: String, val token: String) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("provider", provider).put("token", token)
    companion object {
        fun fromJson(obj: JSONObject): CloudAccount? {
            val id = obj.optString("id"); val provider = obj.optString("provider"); val token = obj.optString("token")
            if (id.isBlank() || provider.isBlank() || token.isBlank()) return null
            return CloudAccount(id, obj.optString("name", provider), provider.lowercase(Locale.ROOT), token)
        }
        fun decode(raw: String): List<CloudAccount> {
            val out = ArrayList<CloudAccount>()
            try {
                val array = JSONArray(raw.ifBlank { "[]" })
                for (i in 0 until array.length()) array.optJSONObject(i)?.let { fromJson(it) }?.let { out.add(it) }
            } catch (_: Exception) { }
            return out
        }
        fun encode(list: List<CloudAccount>): String {
            val array = JSONArray()
            for (item in list) array.put(item.toJson())
            return array.toString()
        }
    }
}

data class RemoteEntry(val name: String, val path: String, val directory: Boolean, val bytes: Long)

class RemoteClient(private val services: YHostedServices, private val connection: RemoteConnection) {
    private fun webdav(): YHostedWebDav {
        val creds = if (connection.username.isNotBlank()) YHostedWebDav.Credentials.basic(connection.username, connection.password)
        else if (connection.password.isNotBlank()) YHostedWebDav.Credentials.bearer(connection.password) else null
        return services.webdav(null, creds)
    }

    private fun webdavUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = connection.host.trimEnd('/')
        val relative = path.trimStart('/')
        if (relative.isEmpty()) return base
        val baseUrl = base.toHttpUrlOrNull()
        if (baseUrl != null) {
            val resolved = baseUrl.resolve(path.trimStart('/'))?.toString()
            if (resolved != null) return resolved
        }
        return base + "/" + relative
    }

    fun list(path: String): List<RemoteEntry> {
        return when (connection.protocol) {
            "webdav" -> webdav().list(webdavUrl(path)).filter { it.name().isNotBlank() && it.href() != webdavUrl(path) }
                .map { RemoteEntry(it.name(), it.href(), it.directory(), it.bytes()) }
            "ftp" -> services.ftp(connection.host, connection.port, YHostedFtp.Credentials(connection.username, connection.password), connection.tls)
                .list(path.ifBlank { "/" }).map { RemoteEntry(it.name(), it.path(), it.directory(), it.bytes()) }
            "smb" -> services.smb(connection.host, connection.port, YHostedSmb.Credentials("", connection.username, connection.password))
                .list(connection.share, path).map { RemoteEntry(it.name(), it.path(), it.directory(), it.bytes()) }
            "sftp" -> services.sftp(connection.host, connection.port, YHostedSftp.Credentials(connection.username, connection.password, connection.keyPath, connection.passphrase))
                .list(path.ifBlank { "/" }).map { RemoteEntry(it.name(), it.path(), it.directory(), it.bytes()) }
            else -> throw IOException("unsupported protocol")
        }
    }

    fun get(path: String, maxBytes: Int = 64 * 1024 * 1024): ByteArray {
        return when (connection.protocol) {
            "webdav" -> webdav().get(webdavUrl(path), maxBytes)
            "ftp" -> services.ftp(connection.host, connection.port, YHostedFtp.Credentials(connection.username, connection.password), connection.tls).get(path, maxBytes)
            "smb" -> services.smb(connection.host, connection.port, YHostedSmb.Credentials("", connection.username, connection.password)).get(connection.share, path, maxBytes)
            "sftp" -> services.sftp(connection.host, connection.port, YHostedSftp.Credentials(connection.username, connection.password, connection.keyPath, connection.passphrase)).get(path, maxBytes)
            else -> throw IOException("unsupported protocol")
        }
    }

    fun put(path: String, data: ByteArray) {
        when (connection.protocol) {
            "webdav" -> webdav().put(webdavUrl(path), data, "application/octet-stream")
            "ftp" -> services.ftp(connection.host, connection.port, YHostedFtp.Credentials(connection.username, connection.password), connection.tls).put(path, data)
            "smb" -> services.smb(connection.host, connection.port, YHostedSmb.Credentials("", connection.username, connection.password)).put(connection.share, path, data)
            "sftp" -> services.sftp(connection.host, connection.port, YHostedSftp.Credentials(connection.username, connection.password, connection.keyPath, connection.passphrase)).put(path, data)
            else -> throw IOException("unsupported protocol")
        }
    }

    fun mkdir(path: String) {
        when (connection.protocol) {
            "webdav" -> webdav().mkdir(webdavUrl(path))
            "ftp" -> services.ftp(connection.host, connection.port, YHostedFtp.Credentials(connection.username, connection.password), connection.tls).mkdir(path)
            "smb" -> services.smb(connection.host, connection.port, YHostedSmb.Credentials("", connection.username, connection.password)).mkdir(connection.share, path)
            "sftp" -> services.sftp(connection.host, connection.port, YHostedSftp.Credentials(connection.username, connection.password, connection.keyPath, connection.passphrase)).mkdir(path)
            else -> throw IOException("unsupported protocol")
        }
    }

    fun delete(path: String) {
        when (connection.protocol) {
            "webdav" -> webdav().delete(webdavUrl(path))
            "ftp" -> services.ftp(connection.host, connection.port, YHostedFtp.Credentials(connection.username, connection.password), connection.tls).delete(path)
            "smb" -> services.smb(connection.host, connection.port, YHostedSmb.Credentials("", connection.username, connection.password)).delete(connection.share, path, true)
            "sftp" -> services.sftp(connection.host, connection.port, YHostedSftp.Credentials(connection.username, connection.password, connection.keyPath, connection.passphrase)).delete(path)
            else -> throw IOException("unsupported protocol")
        }
    }
}

class CloudClient(private val services: YHostedServices, private val provider: String, private val token: String) {
    private val client: OkHttpClient get() = services.streamingHttp()

    private fun getBytes(url: String, maxBytes: Int, headers: Map<String, String> = emptyMap(), postJson: String? = null): ByteArray {
        val builder = Request.Builder().url(url).header("Authorization", "Bearer $token")
        for ((k, v) in headers) builder.header(k, v)
        if (postJson != null) builder.post(postJson.toRequestBody("application/json".toMediaType())) else builder.get()
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Cloud HTTP " + response.code)
            val body = response.body ?: return ByteArray(0)
            try {
                val input = body.byteStream()
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(65536)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    total += n
                    if (total > maxBytes) throw IOException("cloud response too large")
                    out.write(buffer, 0, n)
                }
                return out.toByteArray()
            } finally { body.close() }
        }
    }

    private fun getJson(url: String, headers: Map<String, String> = emptyMap(), postJson: String? = null): JSONObject =
        JSONObject(String(getBytes(url, 4 * 1024 * 1024, headers, postJson), StandardCharsets.UTF_8))

    fun list(folder: String): List<RemoteEntry> {
        return when (provider) {
            "google" -> {
                val id = folder.ifBlank { "root" }
                val q = URLEncoder.encode("'$id' in parents and trashed=false", "UTF-8")
                val json = getJson("https://www.googleapis.com/drive/v3/files?q=$q&pageSize=200&fields=files(id,name,mimeType,size)")
                val files = json.optJSONArray("files") ?: JSONArray()
                val out = ArrayList<RemoteEntry>()
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val directory = f.optString("mimeType") == "application/vnd.google-apps.folder"
                    out.add(RemoteEntry(f.optString("name"), f.optString("id"), directory, f.optString("size", "0").toLongOrNull() ?: 0L))
                }
                out
            }
            "dropbox" -> {
                val body = JSONObject().put("path", if (folder.isBlank() || folder == "root") "" else folder).put("recursive", false).put("limit", 500).toString()
                val json = getJson("https://api.dropboxapi.com/2/files/list_folder", postJson = body)
                val entries = json.optJSONArray("entries") ?: JSONArray()
                val out = ArrayList<RemoteEntry>()
                for (i in 0 until entries.length()) {
                    val e = entries.optJSONObject(i) ?: continue
                    val tag = e.optString(".tag")
                    val directory = tag == "folder"
                    val path = e.optString("path_display", e.optString("id"))
                    out.add(RemoteEntry(e.optString("name"), path, directory, e.optLong("size", 0L)))
                }
                out
            }
            "onedrive" -> {
                val id = folder.ifBlank { "root" }
                val url = if (id == "root") "https://graph.microsoft.com/v1.0/me/drive/root/children"
                else "https://graph.microsoft.com/v1.0/me/drive/items/$id/children"
                val json = getJson(url)
                val values = json.optJSONArray("value") ?: JSONArray()
                val out = ArrayList<RemoteEntry>()
                for (i in 0 until values.length()) {
                    val e = values.optJSONObject(i) ?: continue
                    val directory = e.has("folder")
                    out.add(RemoteEntry(e.optString("name"), e.optString("id"), directory, e.optLong("size", 0L)))
                }
                out
            }
            else -> throw IOException("unsupported cloud provider")
        }
    }

    fun get(id: String, maxBytes: Int = 64 * 1024 * 1024): ByteArray {
        return when (provider) {
            "google" -> getBytes("https://www.googleapis.com/drive/v3/files/$id?alt=media", maxBytes)
            "dropbox" -> getBytes("https://content.dropboxapi.com/2/files/download", maxBytes,
                mapOf("Dropbox-API-Arg" to JSONObject().put("path", id).toString()), postJson = "")
            "onedrive" -> getBytes("https://graph.microsoft.com/v1.0/me/drive/items/$id/content", maxBytes)
            else -> throw IOException("unsupported cloud provider")
        }
    }

    fun put(folder: String, name: String, data: ByteArray) {
        when (provider) {
            "dropbox" -> {
                val path = (if (folder.isBlank() || folder == "root") "" else folder.trimEnd('/')) + "/" + name
                val arg = JSONObject().put("path", path).put("mode", "overwrite").put("autorename", false).put("mute", false).toString()
                val request = Request.Builder().url("https://content.dropboxapi.com/2/files/upload")
                    .header("Authorization", "Bearer $token")
                    .header("Dropbox-API-Arg", arg)
                    .post(data.toRequestBody("application/octet-stream".toMediaType())).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Dropbox upload HTTP " + response.code)
                }
            }
            "onedrive" -> {
                val parent = folder.ifBlank { "root" }
                val childrenUrl = if (parent == "root") "https://graph.microsoft.com/v1.0/me/drive/root/children"
                    else "https://graph.microsoft.com/v1.0/me/drive/items/$parent/children"
                val create = Request.Builder().url(childrenUrl)
                    .header("Authorization", "Bearer $token")
                    .post(JSONObject().put("name", name).put("file", JSONObject()).toString().toRequestBody("application/json".toMediaType())).build()
                val created = client.newCall(create).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("OneDrive create HTTP " + response.code)
                    JSONObject(response.body?.string().orEmpty())
                }
                val id = created.optString("id")
                if (id.isBlank()) throw IOException("OneDrive create returned no id")
                val upload = Request.Builder().url("https://graph.microsoft.com/v1.0/me/drive/items/$id/content")
                    .header("Authorization", "Bearer $token")
                    .put(data.toRequestBody("application/octet-stream".toMediaType())).build()
                client.newCall(upload).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("OneDrive upload HTTP " + response.code)
                }
            }
            "google" -> {
                val metadata = JSONObject().put("name", name)
                val parentId = folder.trim()
                if (parentId.isNotEmpty()) metadata.put("parents", JSONArray().put(if (parentId == "root") "root" else parentId))
                val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
                    .addPart(metadata.toString().toRequestBody("application/json; charset=UTF-8".toMediaType()))
                    .addPart(data.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                val request = Request.Builder().url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
                    .header("Authorization", "Bearer $token")
                    .post(body).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Google Drive upload HTTP " + response.code)
                }
            }
            else -> throw IOException("unsupported cloud provider")
        }
    }
}

/** Local-only or LAN HTTP/FTP read-only server exposing the current granted folder. */
class LanShareServer(
    private val context: Context,
    private val tree: YHostedDocumentTree,
    private val parent: Uri,
    private val allowLan: Boolean,
    httpPort: Int,
    ftpPort: Int
) {
    private val running = AtomicBoolean(false)
    private val sockets = CopyOnWriteArrayList<ServerSocket>()
    private val threads = CopyOnWriteArrayList<Thread>()
    var httpPort: Int = httpPort
        private set
    var ftpPort: Int = ftpPort
        private set
    private val bindAddress: InetAddress = InetAddress.getByName(if (allowLan) "0.0.0.0" else "127.0.0.1")

    fun startHttp(): Boolean {
        if (!running.get()) running.set(true)
        return try {
            val server = ServerSocket(httpPort, 32, bindAddress)
            httpPort = server.localPort
            sockets.add(server)
            val thread = Thread({ httpLoop(server) }, "yfiles-http-share")
            thread.isDaemon = true
            threads.add(thread); thread.start()
            true
        } catch (_: Exception) { false }
    }

    fun startFtp(): Boolean {
        if (!running.get()) running.set(true)
        return try {
            val server = ServerSocket(ftpPort, 32, bindAddress)
            ftpPort = server.localPort
            sockets.add(server)
            val thread = Thread({ ftpLoop(server) }, "yfiles-ftp-share")
            thread.isDaemon = true
            threads.add(thread); thread.start()
            true
        } catch (_: Exception) { false }
    }

    fun stop() {
        running.set(false)
        for (socket in sockets) try { socket.close() } catch (_: Exception) { }
        sockets.clear()
        threads.clear()
    }

    private fun files(): List<YHostedDocumentTree.Item> = try { tree.list(parent) } catch (_: Exception) { emptyList() }

    private fun open(name: String): InputStream? {
        val item = files().firstOrNull { !it.directory() && it.name() == name } ?: return null
        return context.contentResolver.openInputStream(item.uri())
    }

    private fun httpLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val client = try { server.accept() } catch (_: Exception) { break }
            Thread({
                try {
                    client.use { socket ->
                        socket.soTimeout = 10_000
                        val input = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                        val request = input.readLine() ?: return@use
                        val parts = request.split(" ")
                        val rawPath = parts.getOrNull(1) ?: "/"
                        val path = rawPath.substringBefore('?')
                        while (true) { val line = input.readLine() ?: break; if (line.isEmpty()) break }
                        val out = socket.getOutputStream()
                        if (path == "/" || path.isEmpty()) {
                            val html = StringBuilder("<!doctype html><meta charset=utf-8><title>YFiles Share</title><h3>YFiles Share</h3><ul>")
                            for (item in files()) {
                                if (item.directory()) continue
                                val encoded = URLEncoder.encode(item.name(), "UTF-8").replace("+", "%20")
                                html.append("<li><a href=\"/").append(encoded).append("\">").append(item.name().replace("<", "&lt;")).append("</a> (").append(item.bytes()).append(" B)</li>")
                            }
                            html.append("</ul>")
                            val bytes = html.toString().toByteArray(StandardCharsets.UTF_8)
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                            out.write(bytes)
                        } else {
                            val name = URLDecoder.decode(path.removePrefix("/"), "UTF-8")
                            val stream = open(name)
                            if (stream == null) {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                            } else {
                                stream.use { source ->
                                    val item = files().firstOrNull { it.name() == name }
                                    val mime = item?.mime() ?: "application/octet-stream"
                                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${item?.bytes()?.coerceAtLeast(0L) ?: 0L}\r\nConnection: close\r\n\r\n"
                                    out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                                    source.copyTo(out, 64 * 1024)
                                }
                            }
                        }
                        out.flush()
                    }
                } catch (_: Exception) { }
            }, "yfiles-http-client").apply { isDaemon = true; start() }
        }
    }

    private fun ftpLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val client = try { server.accept() } catch (_: Exception) { break }
            Thread({
                try {
                    client.use { socket ->
                        socket.soTimeout = 30_000
                        val reader = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                        val writer = socket.getOutputStream().bufferedWriter(StandardCharsets.UTF_8)
                        fun reply(line: String) { writer.write(line + "\r\n"); writer.flush() }
                        reply("220 YFiles read-only FTP")
                        var dataServer: ServerSocket? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            val space = line.indexOf(' ')
                            val cmd = (if (space < 0) line else line.substring(0, space)).uppercase(Locale.ROOT)
                            val arg = if (space < 0) "" else line.substring(space + 1)
                            when (cmd) {
                                "USER" -> reply("331 Password required")
                                "PASS" -> reply("230 Logged in")
                                "SYST" -> reply("215 UNIX Type: L8")
                                "TYPE" -> reply("200 Type set")
                                "PWD", "XPWD" -> reply("257 \"/\"")
                                "PASV" -> {
                                    try { dataServer?.close() } catch (_: Exception) { }
                                    val ds = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                                    dataServer = ds
                                    reply("227 Entering Passive Mode (127,0,0,1,${ds.localPort / 256},${ds.localPort % 256})")
                                }
                                "LIST", "NLST" -> {
                                    val ds = dataServer
                                    if (ds == null) reply("425 Use PASV first") else {
                                        reply("150 Here comes the directory listing")
                                        try {
                                            ds.use { serverSocket ->
                                                serverSocket.soTimeout = 10_000
                                                val data = serverSocket.accept()
                                                data.use { d ->
                                                    val text = files().filter { !it.directory() }.joinToString("\r\n", postfix = "\r\n") { "-rw-r--r-- 1 owner group ${it.bytes()} Jan 01 00:00 ${it.name()}" }
                                                    d.getOutputStream().write(text.toByteArray(StandardCharsets.UTF_8))
                                                }
                                            }
                                            dataServer = null
                                            reply("226 Transfer complete")
                                        } catch (_: Exception) { reply("425 Data connection failed") }
                                    }
                                }
                                "RETR" -> {
                                    val ds = dataServer
                                    if (ds == null) reply("425 Use PASV first") else {
                                        val stream = open(arg)
                                        if (stream == null) { reply("550 File not found"); try { ds.close() } catch (_: Exception) { }; dataServer = null }
                                        else {
                                            reply("150 Opening data connection")
                                            try {
                                                ds.use { serverSocket ->
                                                    serverSocket.soTimeout = 10_000
                                                    val data = serverSocket.accept()
                                                    data.use { d -> stream.use { it.copyTo(d.getOutputStream(), 64 * 1024) } }
                                                }
                                                dataServer = null
                                                reply("226 Transfer complete")
                                            } catch (_: Exception) { reply("426 Transfer failed") }
                                        }
                                    }
                                }
                                "CWD" -> reply("550 Read-only share")
                                "QUIT" -> { reply("221 Bye"); break }
                                else -> reply("502 Command not implemented")
                            }
                        }
                        try { dataServer?.close() } catch (_: Exception) { }
                    }
                } catch (_: Exception) { }
            }, "yfiles-ftp-client").apply { isDaemon = true; start() }
        }
    }
}
