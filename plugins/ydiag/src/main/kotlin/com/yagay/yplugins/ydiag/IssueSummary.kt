package com.yagay.yplugins.ydiag

import java.util.Locale

/** Original YDiag issue classification, presented over the shared SDK's bounded log tails.
 * Only aggregate counts are emitted; no extra log copies or background monitor. */
object IssueSummary {
    @JvmStatic
    fun classify(line: String): String? {
        val lower = line.lowercase(Locale.ROOT)
        return when {
            "fatal exception" in lower -> "crash"
            "fatal signal 11" in lower || "sigsegv" in lower ||
                "fatal signal 6" in lower || "sigabrt" in lower -> "native"
            "anr in " in lower -> "anr"
            "outofmemoryerror" in lower -> "memory"
            "transactiontoolargeexception" in lower || "deadobjectexception" in lower -> "binder"
            "securityexception" in lower -> "permission"
            "avc: denied" in lower -> "selinux"
            "renderer process" in lower && ("gone" in lower || "crash" in lower) -> "webview"
            "nosuchmethod" in lower || "no such method" in lower ||
                "classnotfoundexception" in lower ||
                ("ydiag.hook" in lower && ("hook_failed" in lower || "error=" in lower)) -> "hook"
            else -> null
        }
    }
    @JvmStatic
    fun summarize(tails: Collection<String>): String = tails.asSequence()
        .flatMap { it.lineSequence() }
        .mapNotNull(::classify)
        .groupingBy { it }.eachCount()
        .toSortedMap().entries.joinToString(", ") { "${it.key}=${it.value}" }
}
