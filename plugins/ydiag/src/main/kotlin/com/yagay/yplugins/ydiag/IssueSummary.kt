package com.yagay.yplugins.ydiag

import com.yagay.common.sdk.diagnostic.YIssueClassifier

/** Business presentation only; all shared classification lives in Common. */
object IssueSummary {
    @JvmStatic
    fun summarize(tails: Collection<String>): String =
        YIssueClassifier.summarize(tails).entries.joinToString(", ") { "${it.key}=${it.value}" }
}
