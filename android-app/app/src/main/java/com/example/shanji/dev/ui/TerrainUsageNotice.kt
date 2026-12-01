package com.example.shanji.dev.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler

@Composable
internal fun TerrainUsageNotice() {
    val uriHandler = LocalUriHandler.current
    var linkFailed by remember { mutableStateOf(false) }
    ShanjiDisclosure("地形使用与许可说明") {
        Text("地形仅在数据包覆盖范围内提供辅助显示，不替代轨迹原始海拔及爬升统计。请同时查看所选资源的来源署名。", style = MaterialTheme.typography.bodySmall)
        Text("以下许可说明适用于 Copernicus DEM GLO-30 来源资源，其他来源应遵守各自许可。GLO-30 是数字表面模型，可能包含植被和建筑物表面，不等同于实测裸地海拔。", style = MaterialTheme.typography.bodySmall)
        Text("依法或受委托负责 Copernicus 计划的组织，不对 Copernicus WorldDEM-30 的任何使用承担责任。数据按现状提供；本产品及其活动不表示获得数据提供方、许可方或 Copernicus 机构的官方背书。", style = MaterialTheme.typography.bodySmall)
        Text("继续分发或公开传播相关资源时，应保留适用的完整来源署名、免责告知及后续传递义务。本说明不代替许可正文，也不表示导入资源已获分发授权。", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = {
            linkFailed = runCatching {
                uriHandler.openUri("https://dataspace.copernicus.eu/sites/default/files/media/files/2025-06/copernicus_contributing_mission_data_access_v2_cop_dem_licenses.pdf")
            }.isFailure
        }) { Text("打开官方许可（GLO-30：第22—24页，需要网络）") }
        if (linkFailed) Text("无法打开许可链接，请检查是否有可用浏览器后重试。", style = MaterialTheme.typography.bodySmall)
    }
}
