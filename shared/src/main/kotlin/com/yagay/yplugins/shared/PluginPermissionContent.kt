package com.yagay.yplugins.shared

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.yagay.common.compose.YHostedPermissionCenter
import com.yagay.common.hosted.YHostedPermissionGroup
import com.yagay.common.hosted.YHostedPermissionItem

/** Capability metadata a standalone plugin shell can render without the YPlugs host. */
data class PluginCapability(
    val id: String,
    val title: String,
    val description: String = "",
    val required: Boolean = false
)

/**
 * Shared permission screen for a standalone plugin app. Hosted mode keeps using the centralized
 * YPlugs permission center; a standalone app can call this composable with its own capability list
 * and grant state.
 */
@Composable
fun PluginPermissionContent(
    title: String,
    capabilities: List<PluginCapability>,
    granted: (String) -> Boolean,
    actionLabel: String = "",
    onAction: ((String) -> Unit)? = null,
    settingsFor: ((String) -> Intent?)? = null,
    onRefresh: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val items = capabilities.map { capability ->
        YHostedPermissionItem(
            capability.id,
            capability.title,
            capability.description,
            granted(capability.id),
            capability.required,
            if (onAction != null) actionLabel else "",
            onAction?.let { action -> Runnable { action(capability.id) } },
            settingsFor?.invoke(capability.id)
        )
    }
    YHostedPermissionCenter(listOf(YHostedPermissionGroup(title, items)), modifier, onRefresh)
}
