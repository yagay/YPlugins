package com.yagay.yplugins.yfiles

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.github.junrar.Archive
import com.yagay.common.services.hosted.YHostedDocumentTree
import java.io.File
import java.io.IOException
import org.apache.commons.compress.archivers.sevenz.SevenZFile

data class ExtraArchiveEntry(val name: String, val directory: Boolean, val size: Long)

object ArchiveSupport {
    private fun segments(name: String): List<String> {
        val cleaned = name.replace('\\', '/').trimStart('/')
        val parts = cleaned.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        return parts.map { it.take(200) }.take(64)
    }

    private fun mime(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log") -> "text/plain"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".pdf") -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    private fun createDirs(resolver: ContentResolver, tree: YHostedDocumentTree, parent: Uri, rootName: String, dirs: MutableMap<String, Uri>, segments: List<String>): Pair<Uri, String> {
        val base = dirs[""] ?: tree.createDirectory(parent, rootName).also { dirs[""] = it }
        var current = base
        var prefix = ""
        for (i in 0 until segments.size - 1) {
            prefix = if (prefix.isEmpty()) segments[i] else prefix + "/" + segments[i]
            current = dirs[prefix] ?: tree.createDirectory(current, segments[i]).also { dirs[prefix] = it }
        }
        return current to segments.last()
    }

    fun list(file: File, archiveName: String): List<ExtraArchiveEntry> {
        val lower = archiveName.lowercase()
        return when {
            lower.endsWith(".7z") -> {
                val rows = ArrayList<ExtraArchiveEntry>()
                SevenZFile(file).use { seven ->
                    for (entry in seven.entries) {
                        rows.add(ExtraArchiveEntry(entry.name, entry.isDirectory, entry.size))
                        if (rows.size >= 4000) break
                    }
                }
                rows
            }
            lower.endsWith(".rar") -> {
                val rows = ArrayList<ExtraArchiveEntry>()
                Archive(file).use { archive ->
                    for (header in archive.fileHeaders) {
                        val name = header.fileNameString ?: header.fileNameW ?: continue
                        rows.add(ExtraArchiveEntry(name, header.isDirectory, header.fullUnpackSize))
                        if (rows.size >= 4000) break
                    }
                }
                rows
            }
            else -> throw IOException("unsupported archive")
        }
    }

    fun extract(file: File, archiveName: String, tree: YHostedDocumentTree, parent: Uri, resolver: ContentResolver, rootName: String): Int {
        val lower = archiveName.lowercase()
        val dirs = HashMap<String, Uri>()
        var count = 0
        when {
            lower.endsWith(".7z") -> {
                SevenZFile(file).use { seven ->
                    var entry = seven.nextEntry
                    while (entry != null) {
                        val parts = segments(entry.name)
                        if (parts.isNotEmpty()) {
                            if (entry.isDirectory) {
                                val (dir, name) = createDirs(resolver, tree, parent, rootName, dirs, parts)
                                val key = parts.joinToString("/")
                                if (!dirs.containsKey(key)) dirs[key] = tree.createDirectory(dir, name)
                            } else {
                                val (dir, name) = createDirs(resolver, tree, parent, rootName, dirs, parts)
                                val outUri = DocumentsContract.createDocument(resolver, dir, mime(name), name) ?: throw IOException("create failed")
                                resolver.openOutputStream(outUri, "w")?.use { out ->
                                    seven.getInputStream(entry).use { input -> input.copyTo(out, 64 * 1024) }
                                }
                                count++
                            }
                        }
                        entry = seven.nextEntry
                    }
                }
            }
            lower.endsWith(".rar") -> {
                Archive(file).use { archive ->
                    for (header in archive.fileHeaders) {
                        val raw = header.fileNameString ?: header.fileNameW ?: continue
                        val parts = segments(raw)
                        if (parts.isEmpty()) continue
                        if (header.isDirectory) {
                            val (dir, name) = createDirs(resolver, tree, parent, rootName, dirs, parts)
                            val key = parts.joinToString("/")
                            if (!dirs.containsKey(key)) dirs[key] = tree.createDirectory(dir, name)
                        } else {
                            val (dir, name) = createDirs(resolver, tree, parent, rootName, dirs, parts)
                            val outUri = DocumentsContract.createDocument(resolver, dir, mime(name), name) ?: throw IOException("create failed")
                            resolver.openOutputStream(outUri, "w")?.use { out -> archive.extractFile(header, out) }
                            count++
                        }
                    }
                }
            }
            else -> throw IOException("unsupported archive")
        }
        return count
    }
}
