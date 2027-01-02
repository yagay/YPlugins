package com.yagay.yplugins.shared

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.yagay.common.compose.YHostedActionRow
import com.yagay.common.compose.YHostedBanner
import com.yagay.common.compose.YHostedMetricGrid
import com.yagay.common.compose.YHostedSegmented
import com.yagay.common.compose.YHostedValueRow
import com.yagay.common.compose.YIcon
import com.yagay.common.compose.YSection
import com.yagay.common.compose.yCommonAppearance
import com.yagay.common.compose.yCommonCardPaddingH
import com.yagay.common.compose.yCommonCardPaddingV
import com.yagay.common.compose.yCommonLabelGap
import com.yagay.common.compose.yCommonSmallIconSize
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.ui.UiPalette
import kotlinx.coroutines.delay

@Composable
fun PluginStatusOverview(
    model: PluginStatusModel,
    zh: Boolean,
    pluginId: String,
    onRefresh: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var refreshTick by remember { mutableIntStateOf(0) }
    var detailOpen by remember { mutableStateOf(false) }
    LaunchedEffect(pluginId) {
        while (true) {
            delay(5_000)
            refreshTick++
        }
    }
    val hostSnapshot = remember(pluginId, refreshTick) { PluginStatusHost.snapshot(context, pluginId) }
    val requiredScopes = remember(pluginId) { PluginStatusHost.requiredPackages(pluginId) }
    val installedPackages = remember(pluginId, refreshTick) { PluginStatusHost.installedPackages(context, requiredScopes) }
    val hostGroup = remember(hostSnapshot, zh, pluginId, installedPackages) {
        PluginStatusHost.hostGroup(hostSnapshot, zh, pluginId, installedPackages)
    }
    val evidenceState = remember(pluginId, refreshTick) { PluginStatusHost.evidence(context, pluginId) }
    val evidenceGroup = remember(evidenceState, zh, refreshTick) {
        PluginStatusHost.evidenceGroup(evidenceState, zh)
    }
    val groups = remember(hostGroup, model.groups, evidenceGroup) {
        listOf(hostGroup) + model.groups + listOfNotNull(evidenceGroup)
    }
    var expanded by remember { mutableStateOf<String?>(groups.firstOrNull()?.id) }
    val groupIds = groups.map { it.id }
    LaunchedEffect(groupIds) {
        if (expanded == null || expanded !in groupIds) expanded = groupIds.firstOrNull()
    }
    val note = model.note.ifBlank {
        if (zh) "展示最近运行证据，不代表进程此刻仍在线。"
        else "Shows recent runtime evidence; not a claim that the process is currently alive."
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        YHostedBanner(text = note, tone = YHostedTone.NEUTRAL)
        YSection(model.title) {
            Row(
                Modifier.fillMaxWidth().padding(
                    horizontal = yCommonCardPaddingH().dp,
                    vertical = yCommonCardPaddingV().dp
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusPill(model.state.label(zh), model.state.tone)
                Column(
                    Modifier.weight(1f).padding(start = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(model.summary, style = MaterialTheme.typography.bodyMedium)
                    if (model.stateDetail.isNotBlank()) {
                        Text(
                            model.stateDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (model.metrics.isNotEmpty()) {
                YHostedMetricGrid(
                    model.metrics.map { metric ->
                        YHostedMetric(metric.label, metric.value, metric.summary, metric.tone)
                    },
                    columns = 2
                )
            }
            if (model.features.isNotEmpty()) {
                val counts = model.features.groupingBy { it.state }.eachCount()
                    .entries.sortedBy { it.key.ordinal }
                    .map { (state, count) ->
                        YHostedMetric(
                            label = state.label(zh),
                            value = count.toString(),
                            tone = state.tone
                        )
                    }
                YHostedMetricGrid(counts, columns = 2)
                YHostedActionRow(
                    title = if (zh) "功能检测详情" else "Feature details",
                    summary = if (zh) "按状态筛选 ${model.features.size} 项功能" else "Filter ${model.features.size} features by state",
                    value = model.features.size.toString(),
                    icon = "grid",
                    onClick = { detailOpen = true }
                )
            }
            YHostedActionRow(
                title = if (zh) "刷新状态" else "Refresh status",
                summary = if (zh) "重新读取宿主状态与运行证据" else "Reload host state and runtime evidence",
                icon = "refresh",
                onClick = {
                    refreshTick++
                    onRefresh?.invoke()
                }
            )
        }
        YSection(if (zh) "状态详情" else "Status details") {
            groups.forEachIndexed { index, group ->
                if (index > 0) StatusDivider()
                StatusCollapsibleGroup(
                    group = group,
                    expanded = expanded == group.id,
                    onToggle = { open -> expanded = if (open) group.id else null }
                ) {
                    group.rows.forEach { row ->
                        YHostedValueRow(
                            label = row.label,
                            value = row.value,
                            summary = row.summary,
                            tone = row.tone
                        )
                    }
                }
            }
        }
    }
    if (detailOpen) {
        val states = model.features.map { it.state }.distinct().sortedBy { it.ordinal }
        val labels = listOf(if (zh) "全部" else "All") + states.map { it.label(zh) }
        var filter by remember(states, zh) { mutableIntStateOf(0) }
        AlertDialog(
            onDismissRequest = { detailOpen = false },
            title = { Text(if (zh) "功能检测详情" else "Feature details") },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    if (states.isNotEmpty()) {
                        YHostedSegmented(
                            labels = labels,
                            selected = filter.coerceIn(0, labels.lastIndex),
                            onSelect = { filter = it }
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    val shown = if (filter <= 0) model.features
                    else model.features.filter { it.state == states.getOrNull(filter - 1) }
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                    ) {
                        if (shown.isEmpty()) {
                            Text(
                                if (zh) "当前筛选下没有功能项" else "No features for this filter",
                                Modifier.fillMaxWidth().padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                        shown.forEach { feature ->
                            YHostedValueRow(
                                label = feature.title,
                                value = feature.state.label(zh),
                                summary = feature.reason,
                                tone = feature.state.tone
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { detailOpen = false }) {
                    Text(if (zh) "关闭" else "Close")
                }
            }
        )
    }
}

@Composable
private fun StatusPill(text: String, tone: YHostedTone) {
    val appearance = yCommonAppearance()
    val color = when (tone) {
        YHostedTone.SUCCESS -> Color(appearance.success)
        YHostedTone.WARNING -> Color(appearance.warning)
        YHostedTone.DANGER -> Color(appearance.danger)
        YHostedTone.INFO, YHostedTone.ACCENT -> MaterialTheme.colorScheme.primary
        YHostedTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.14f)) {
        Text(
            text,
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = color
        )
    }
}

private data class StatusToneColors(
    val header: Color,
    val body: Color,
    val title: Color,
    val summary: Color,
    val divider: Color
)

@Composable
private fun statusToneColors(): StatusToneColors {
    val appearance = yCommonAppearance()
    val tone = UiPalette.expandedColors(appearance.surface, appearance.accent, appearance.secondary)
    val dividerRgb = blendRgb(tone.body, appearance.secondary, if (appearance.dark) .23f else .22f)
    return StatusToneColors(
        header = Color(0xFF000000.toInt() or tone.header),
        body = Color(0xFF000000.toInt() or tone.body),
        title = Color(0xFF000000.toInt() or tone.title),
        summary = Color(0xFF000000.toInt() or tone.summary),
        divider = Color(0xFF000000.toInt() or dividerRgb)
    )
}

private fun blendRgb(a: Int, b: Int, f: Float): Int {
    fun channel(shift: Int): Int =
        (((a shr shift and 0xFF) * (1 - f) + (b shr shift and 0xFF) * f).toInt() shl shift)
    return channel(16) or channel(8) or channel(0)
}

@Composable
private fun StatusDivider() {
    Box(
        Modifier.fillMaxWidth()
            .padding(horizontal = yCommonCardPaddingH().dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

@Composable
private fun StatusCollapsibleGroup(
    group: PluginStatusGroup,
    expanded: Boolean,
    onToggle: (Boolean) -> Unit,
    content: @Composable () -> Unit
) {
    val tone = statusToneColors()
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .background(if (expanded) tone.header else Color.Transparent)
                .clickable { onToggle(!expanded) }
                .padding(horizontal = yCommonCardPaddingH().dp, vertical = yCommonCardPaddingV().dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    group.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (expanded) tone.title else MaterialTheme.colorScheme.primary
                )
                if (group.summary.isNotBlank()) {
                    Text(
                        group.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (expanded) tone.summary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            YIcon(
                "chevron-down",
                Modifier.padding(start = yCommonLabelGap().dp).size(yCommonSmallIconSize().dp)
                    .rotate(if (expanded) 180f else 0f),
                if (expanded) tone.summary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().background(tone.body)) {
                Box(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = yCommonCardPaddingH().dp)
                        .height(1.dp)
                        .background(tone.divider)
                )
                Column(Modifier.fillMaxWidth()) { content() }
            }
        }
    }
}
