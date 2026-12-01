package com.example.shanji.dev.ui

enum class AppTab(
    val route: String,
    val label: String,
    val symbol: String,
) {
    HOME(route = "home", label = "首页", symbol = "⌂"),
    MAP(route = "map", label = "地图", symbol = "⌖"),
    RECORD(route = "record", label = "记录", symbol = "◷"),
    PROFILE(route = "profile", label = "我的", symbol = "◎"),
}

internal fun shouldRefreshImportLibraryOnTabChange(currentTab: AppTab, targetTab: AppTab): Boolean =
    currentTab != targetTab && targetTab in setOf(AppTab.HOME, AppTab.MAP, AppTab.PROFILE)

enum class PageConnectionState {
    NOT_CONNECTED,
    LOCAL_IMPORT,
    LOCAL_RECORDING,
    LOCAL_PROFILE,
    LOCAL_MAP,
}

data class PageCopy(
    val eyebrow: String,
    val title: String,
    val description: String,
    val connectionState: PageConnectionState = PageConnectionState.NOT_CONNECTED,
)

fun pageCopyFor(tab: AppTab): PageCopy = when (tab) {
    AppTab.HOME -> PageCopy(
        eyebrow = "你的徒步档案",
        title = "本机 GPX 档案",
        description = "导入 GPX 并在本机查看活动路线、记录和统计；地图需完成配置并经你同意后启用。",
        connectionState = PageConnectionState.LOCAL_IMPORT,
    )

    AppTab.MAP -> PageCopy(
        eyebrow = "路线与位置",
        title = "地图与轨迹",
        description = "查看本机已保存的活动轨迹；启用地图服务前会先说明数据使用方式并征求同意。",
        connectionState = PageConnectionState.LOCAL_MAP,
    )

    AppTab.RECORD -> PageCopy(
        eyebrow = "记录一次徒步",
        title = "手机 GPS 记录",
        description = "仅在你主动开始后请求定位并运行前台记录服务；权限与服务状态会在记录页说明。",
        connectionState = PageConnectionState.LOCAL_RECORDING,
    )

    AppTab.PROFILE -> PageCopy(
        eyebrow = "个人足迹",
        title = "我的徒步",
        description = "查看本机活动累计与外观设置。档案只保存在这台设备上。",
        connectionState = PageConnectionState.LOCAL_PROFILE,
    )
}
