package com.yagay.yplugins.ydownload.api

import com.yagay.yplugins.ydownload.canEditRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YDownloadFilterTest {
    @Test
    fun queueTabOnlyContainsQueuedPendingItems() {
        val items = listOf(
            item("a", YDownloadState.Pending, queued = true),
            item("b", YDownloadState.Pending, queued = false),
            item("c", YDownloadState.Downloading, queued = false),
        )
        assertEquals(listOf("a"), items.forTab(YDownloadTab.Queue).map { it.id })
    }

    @Test
    fun searchMatchesNameAndUrlIgnoringCase() {
        val items = listOf(
            item("a", YDownloadState.Completed, name = "Ubuntu.iso", url = "https://example.com/ubuntu.iso"),
            item("b", YDownloadState.Completed, name = "notes.txt", url = "https://mirror.example.com/file"),
        )
        assertEquals(listOf("a"), items.forTab(YDownloadTab.All, query = "UBUNTU").map { it.id })
    }

    @Test
    fun requestEditingRequiresAnUnstartedTaskWithoutOutput() {
        val draft = item("draft", YDownloadState.Pending)
        assertTrue(draft.canEditRequest())
        assertTrue(draft.copy(state = YDownloadState.Scheduled).canEditRequest())
        assertFalse(draft.copy(state = YDownloadState.Downloading).canEditRequest())
        assertFalse(draft.copy(state = YDownloadState.Completed).canEditRequest())
        assertFalse(draft.copy(state = YDownloadState.Paused, downloadedBytes = 1).canEditRequest())
        assertFalse(draft.copy(outputUri = "content://example.test/partial").canEditRequest())
        assertFalse(draft.copy(systemId = 1).canEditRequest())
        assertFalse(draft.copy(chunks = listOf(YDownloadChunk(0, 99, 0))).canEditRequest())
    }

    private fun item(
        id: String,
        state: YDownloadState,
        queued: Boolean = false,
        name: String = id,
        url: String = "https://example.com/$id",
    ) = YDownloadItem(
        id = id,
        url = url,
        fileName = name,
        outputUri = null,
        mimeType = "",
        totalBytes = 100,
        downloadedBytes = 0,
        state = state,
        speedBytesPerSecond = 0,
        etaSeconds = 0,
        addedAtMillis = 0,
        completedAtMillis = null,
        errorMessage = null,
        supportsRanges = true,
        queued = queued,
        referer = null,
        userAgent = null,
        cookies = null,
        username = null,
        password = null,
    )
}
