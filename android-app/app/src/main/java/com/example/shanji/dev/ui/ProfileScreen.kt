package com.example.shanji.dev.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.example.shanji.dev.R
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.AppTheme
import com.example.shanji.dev.data.activityOverview
import java.util.Locale

@Composable
fun ProfileScreen(
    activityState: ImportScreenState,
    selectedTheme: AppTheme,
    onThemeSelected: (AppTheme) -> Unit,
    onManageActivities: () -> Unit,
    onOpenRecording: () -> Unit,
    onOpenCommunity: (() -> Unit)? = null,
    onOpenRoutes: (() -> Unit)? = null,
    appearanceRequest: Int = 0,
) {
    val context = LocalContext.current
    val versionName = remember(context) {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull()
            ?.takeIf(String::isNotBlank)
            ?: "未知版本"
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Image(painterResource(R.drawable.home_mountain_header), contentDescription = null,
            modifier = Modifier.fillMaxWidth().height(86.dp).clip(RoundedCornerShape(10.dp)),
            contentScale = ContentScale.Crop)
        ShanjiPanel {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val totals = remember(activityState.activities) { activityOverview(activityState.activities) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.runtime.CompositionLocalProvider(
                            androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.primary
                        ) { HikeIcon() }
                        Text("徒步累计", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    if (activityState.activities.isNotEmpty()) Text("${totals.activityCount} 次徒步",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when {
                    activityState.loading && activityState.activities.isEmpty() -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("正在读取本机活动…")
                    }
                    activityState.error != null && activityState.activities.isEmpty() -> {
                        Text("暂时无法读取活动", color = MaterialTheme.colorScheme.error)
                    }
                    activityState.activities.isEmpty() -> Text("还没有已保存的徒步活动。")
                    else -> {
                        val distance = totals.metrics.getValue("distance").value
                        val time = totals.metrics.getValue("total_time").value
                        val ascent = totals.metrics.getValue("elevation_gain").value
                        Text(distance?.let { String.format(Locale.ROOT, "%.1f 公里", it / 1000) } ?: "— 公里",
                            style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            ProfileTotal("总用时", time?.let(::profileDuration) ?: "—", Modifier.weight(1f))
                            ProfileTotal("累计爬升", ascent?.let { String.format(Locale.ROOT, "%.0f 米", it) } ?: "—",
                                Modifier.weight(1f))
                        }
                        if (activityState.loading) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        } else if (activityState.error != null) Text("活动更新失败",
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        ShanjiPanel {
            Column {
                ShanjiEntry("活动与档案", onManageActivities, icon = { ShanjiTabIcon(AppTab.HOME) })
                if (onOpenRoutes != null) {
                    HorizontalDivider(thickness = 0.5.dp)
                    ShanjiEntry("个人路线库", onOpenRoutes, icon = { ShanjiTabIcon(AppTab.MAP) })
                }
                if (onOpenCommunity != null) {
                    HorizontalDivider(thickness = 0.5.dp)
                    ShanjiEntry("社区", onOpenCommunity, icon = { CommunityEntryIcon(Modifier.size(22.dp)) }, badge = "准备中")
                }
            }
        }
        Text("偏好与帮助", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface)
        ShanjiPanel { Column(Modifier.padding(horizontal = 12.dp)) {
        ShanjiDisclosure("记录权限") { DeviceAccessCard(onOpenRecording) }
        HorizontalDivider(thickness = 0.5.dp)
        ShanjiDisclosure("外观设置", openRequest = appearanceRequest) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("外观", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    appThemeOptions.forEach { (theme, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = selectedTheme == theme,
                                    onClick = { onThemeSelected(theme) },
                                    role = Role.RadioButton,
                                )
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selectedTheme == theme, onClick = null)
                            Text(label, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }

        }
        HorizontalDivider(thickness = 0.5.dp)
        ShanjiDisclosure("数据与帮助") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("本机数据", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("活动、轨迹与照片保存在这台设备上，不会自动上传。卸载应用会清除本机数据；需要换机时，请先在活动档案管理中导出个人档案包并妥善保管。")
                    ShanjiDisclosure("本地使用帮助") {
                        Text("先选对 GPX 入口", style = MaterialTheme.typography.titleSmall)
                        Text("首页“导入 GPX”用于创建活动档案；“打开个人路线库”中的导入用于计划和参考，不增加活动次数。文件须为 WGS84 GPX，路线每份不超过 1 MiB。")
                        Text("批量导入逐份确认", style = MaterialTheme.typography.titleSmall)
                        Text("路线库一次最多选20份。每份先预览、可改名，再明确保存或跳过；点“读取下一份”才继续。取消剩余队列会保留已保存路线。逐份结果只在本页保留，进入详情或离页后清除。")
                        Text("查找、参考与备份选择", style = MaterialTheme.typography.titleSmall)
                        Text("搜索、来源和相同文件筛选可一起使用；找不到新路线时先清除筛选。记录参考与备份多选互不影响。路线先显示20条，可继续显示；“选择全部匹配路线”也包括尚未显示的匹配项。备份选择保留被筛选隐藏的勾选，导出前请核对清单。相同文件的副本各自独立，不会自动合并或删除。")
                        Text("按需要选择备份范围", style = MaterialTheme.typography.titleSmall)
                        Text("“概览与档案备份”可导出完整个人档案或仅个人路线库；在路线库勾选后可导出所选路线。路线包不含活动、照片、备注或活动参考快照。完整档案也不包含未完成记录。恢复先看新增、已存在和冲突明细，再确认追加；不会覆盖已有资料。")
                        Text("区分实际记录和出发参考", style = MaterialTheme.typography.titleSmall)
                        Text("活动详情“保存原 GPX 到文件”取回本次活动轨迹；有完整出发参考的活动还可“导出出发参考 GPX”，取回当时参考，即使当前路线已改或删除。GPX保留原有位置、时间等信息，不是隐私清理副本，也不是完整备份。")
                        Text("离线与在线地图", style = MaterialTheme.typography.titleSmall)
                        Text("本机轨迹图可查看线形，不等于离线道路底图。在线底图切换位于“地图与地形设置”，需要网络及相应同意；切换地图不会开始记录。")
                    }
                    Spacer(Modifier.height(2.dp))
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            "开发版 $versionName",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
        }
        } }
    }
}

@Composable
private fun ProfileTotal(label: String, value: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall)
    }
}

private fun profileDuration(seconds: Double): String {
    val wholeSeconds = seconds.toLong()
    val minutes = wholeSeconds / 60
    val hours = minutes / 60
    return when {
        hours > 0 && minutes % 60 == 0L -> "$hours 小时"
        hours > 0 -> "$hours 小时 ${minutes % 60} 分"
        minutes > 0 -> "$minutes 分钟"
        else -> "$wholeSeconds 秒"
    }
}

private val appThemeOptions = listOf(
    AppTheme.SYSTEM to "跟随系统",
    AppTheme.LIGHT to "浅色",
    AppTheme.DARK to "深色",
)

