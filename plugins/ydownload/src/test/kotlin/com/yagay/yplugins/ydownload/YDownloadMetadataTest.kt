package com.yagay.yplugins.ydownload

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class YDownloadMetadataTest {
    @Test
    fun sanitizeFileNameRemovesReservedCharacters() {
        assertEquals("a_b_c_.zip", YDownloadMetadataFetcher.sanitizeFileName("a:b/c?.zip"))
    }

    @Test
    fun extraHeadersKeepColonsInValuesAndRejectDuplicateOrReservedNames() {
        assertEquals(mapOf("X-Example" to "a:b"), parseRequestHeaders("X-Example: a:b"))
        assertThrows(IllegalArgumentException::class.java) {
            parseRequestHeaders("X-Example: first\nx-example: second")
        }
        assertThrows(IllegalArgumentException::class.java) { parseRequestHeaders("Range: bytes=5-10") }
        assertThrows(IllegalArgumentException::class.java) { parseRequestHeaders("X-Example: a\rb") }
    }

    @Test
    fun originBoundRequestRejectsPlainHttp() {
        val request = Request.Builder().url("http://example.test/file")
            .applyHeaders(null, null, "session=value", null, null).build()
        assertThrows(IllegalStateException::class.java) { OkHttpClient().newScopedCall(request) }
    }
}
