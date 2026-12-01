package com.example.shanji.dev.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
@Composable
fun ShanjiApp(
    imports: ImportViewModel,
    recording: RecordViewModel,
    settings: AppSettingsViewModel,
    map: MapViewModel,
    onRecordAction: (RecordAction) -> Unit,
    openRecordingRequest: Int = 0,
    openNavigationRequest: Int = 0,
    personalRoutes: PersonalRouteViewModel? = null,
    community: CommunityViewModel? = null,
) {
    val context = LocalContext.current
    var selectedRoute by rememberSaveable { mutableStateOf(AppTab.HOME.route) }
    var routeLibraryVisible by rememberSaveable { mutableStateOf(false) }
    var communityVisible by rememberSaveable { mutableStateOf(false) }
    var showAllActivities by rememberSaveable { mutableStateOf(false) }
    var appearanceRequest by rememberSaveable { mutableStateOf(0) }
    val libraryStateHolder = rememberSaveableStateHolder()
    val mapScrollState = rememberScrollState()
    val homeScrollState = rememberScrollState()
    val historyScrollState = rememberScrollState()
    val profileScrollState = rememberScrollState()
    val recordScrollState = rememberScrollState()
    val routeLibraryScrollState = rememberScrollState()
    val routeDetailId = personalRoutes?.state?.detail?.route?.id
    val routeDetailScrollState = androidx.compose.runtime.key(routeDetailId) { rememberScrollState() }
    val communityScrollState = rememberScrollState()
    val detailScrollState = androidx.compose.runtime.key(imports.state.selectedId) { rememberScrollState() }
    LaunchedEffect(openRecordingRequest) {
        if (openRecordingRequest > 0) {
            community?.setVisible(false)
            selectedRoute = AppTab.RECORD.route
        }
    }
    LaunchedEffect(openNavigationRequest) {
        if (openNavigationRequest > 0) {
            community?.setVisible(false)
            selectedRoute = AppTab.MAP.route
            com.example.shanji.dev.navigation.BackgroundNavigation.state.activityId?.let { id ->
                imports.state.activities.firstOrNull { it.activity.id == id }?.let(map::selectActivity)
            }
        }
    }
    val selectedTab = AppTab.entries.firstOrNull { it.route == selectedRoute } ?: AppTab.HOME
    val fullRecording = selectedTab == AppTab.RECORD && showFullRecording(recording.state.phase)
    LaunchedEffect(community?.state?.savedRoutesRevision) {
        if ((community?.state?.savedRoutesRevision ?: 0L) > 0L) personalRoutes?.refresh()
    }
    LaunchedEffect(selectedTab, routeLibraryVisible, imports.state.busy, imports.state.loading) {
        if (selectedTab == AppTab.HOME && routeLibraryVisible && !imports.state.busy && !imports.state.loading) {
            personalRoutes?.refresh()
        }
    }
    // Deletion from the library must invalidate the map even while that page is not mounted.
    LaunchedEffect(imports.state.activities, map.state.selectedActivityId) {
        val selectedId = map.state.selectedActivityId
        if (selectedId != null && imports.state.activities.none { it.activity.id == selectedId }) {
            map.selectActivity(null)
        }
    }
    val background = com.example.shanji.dev.navigation.BackgroundNavigation.state
    LaunchedEffect(imports.state.activities, imports.state.loading, background.sessionId, background.active) {
        if (background.active && !imports.state.loading && imports.state.activities.none { it.activity.id == background.activityId }) {
            com.example.shanji.dev.navigation.BackgroundNavigationClient.command(context, com.example.shanji.dev.navigation.NAV_STOP)
        }
    }
    val page = pageCopyFor(selectedTab)
    val selectTab: (AppTab) -> Unit = { tab ->
        if (selectedTab != tab) {
            if (selectedTab == AppTab.PROFILE && communityVisible) community?.setVisible(false)
            if (tab != AppTab.PROFILE) communityVisible = false
            selectedRoute = tab.route
            if (shouldRefreshImportLibraryOnTabChange(selectedTab, tab)) imports.refresh()
        }
    }

    BackHandler(selectedTab == AppTab.HOME && imports.state.selectedId == null && showAllActivities && !routeLibraryVisible) {
        showAllActivities = false
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (!fullRecording && (!communityVisible || selectedTab != AppTab.PROFILE)) Surface(color = MaterialTheme.colorScheme.background) {
                Column {
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    Row(Modifier.fillMaxWidth().navigationBarsPadding().height(56.dp).selectableGroup()) {
                        AppTab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = selectedTab == tab,
                                onClick = { selectTab(tab) },
                                icon = { ShanjiTabIcon(tab, selectedTab == tab) },
                                label = { Text(tab.label, fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    indicatorColor = Color.Transparent,
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { contentPadding ->
        if (fullRecording) {
            Box(Modifier.fillMaxSize()) {
                Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .height(contentPadding.calculateBottomPadding()).background(recordingPanelColor))
                FullRecordingScreen(recording.state, onRecordAction, Modifier.fillMaxSize().padding(contentPadding))
            }
            return@Scaffold
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(contentPadding)
                .verticalScroll(when (selectedTab) {
                    AppTab.MAP -> mapScrollState
                    AppTab.RECORD -> recordScrollState
                    AppTab.PROFILE -> if (communityVisible) communityScrollState else profileScrollState
                    AppTab.HOME -> when {
                        imports.state.selectedId != null -> detailScrollState
                        routeLibraryVisible -> if (routeDetailId != null) routeDetailScrollState else routeLibraryScrollState
                        showAllActivities -> historyScrollState
                        else -> homeScrollState
                    }
                })
                .padding(horizontal = 16.dp),
        ) {
            val activityDetailVisible = selectedTab == AppTab.HOME && imports.state.selectedId != null
            val libraryVisible = selectedTab == AppTab.HOME && (routeLibraryVisible || showAllActivities)
            if (selectedTab != AppTab.RECORD &&
                (!communityVisible || selectedTab != AppTab.PROFILE) && !activityDetailVisible && !libraryVisible) {
                Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (selectedTab == AppTab.HOME) MountainArtwork(Modifier.size(38.dp, 28.dp))
                    Text(if (selectedTab == AppTab.HOME) "山迹" else selectedTab.label,
                        Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    if (selectedTab == AppTab.HOME || selectedTab == AppTab.PROFILE) {
                        IconButton(onClick = { appearanceRequest++; selectTab(AppTab.PROFILE) },
                            modifier = Modifier.semantics { contentDescription = "外观设置" }) {
                            Text("⚙︎", fontSize = 23.sp, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            if (selectedTab == AppTab.HOME) {
                if (imports.state.selectedId == null) {
                    val monthly = androidx.compose.runtime.remember(imports.state.activities) {
                        com.example.shanji.dev.data.activityOverview(imports.state.activities, java.time.YearMonth.now())
                    }
                    val monthlyDistance = monthly.metrics.getValue("distance")
                    if (!routeLibraryVisible && !showAllActivities) Box(Modifier.fillMaxWidth().height(208.dp)) {
                        Image(painterResource(com.example.shanji.dev.R.drawable.home_mountain_header),
                            contentDescription = null, contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize())
                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                            MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                            MaterialTheme.colorScheme.background.copy(alpha = 0.45f), Color.Transparent,
                            MaterialTheme.colorScheme.background.copy(alpha = 0.80f)))))
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("我的徒步", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            Text(
                                if (monthlyDistance.partial || monthlyDistance.unknownCount > 0 && monthlyDistance.value != null)
                                    "本月累计 · 部分数据" else "本月累计",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if ((imports.state.loading || imports.state.error != null) && imports.state.activities.isEmpty()) {
                                Text(if (imports.state.loading) "正在读取…" else "暂时无法读取",
                                    style = MaterialTheme.typography.bodyMedium)
                            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                val distance = monthlyDistance.value?.let {
                                    String.format(java.util.Locale.ROOT, "%.1f 公里", it / 1000)
                                } ?: if (monthly.activityCount == 0 && monthly.excludedCount == 0) "0.0 公里" else "— 公里"
                                Text(distance, Modifier.weight(1f), maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Box(Modifier.width(1.dp).height(26.dp).background(MaterialTheme.colorScheme.outline))
                                Text("${monthly.activityCount} 次徒步", Modifier.weight(1f), maxLines = 1,
                                    style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                    if (!routeLibraryVisible && !showAllActivities) HomeRecordCard(recording.state, onOpenRecording = { selectTab(AppTab.RECORD) })
                    Spacer(Modifier.height(8.dp))
                }
                if (personalRoutes != null && imports.state.selectedId == null && !showAllActivities && !routeLibraryVisible) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(modifier = Modifier.weight(1f).defaultMinSize(minHeight = 56.dp), shape = RoundedCornerShape(12.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp), onClick = {
                        routeLibraryVisible = true
                    }) {
                        ShanjiTabIcon(AppTab.MAP)
                        Spacer(Modifier.size(4.dp))
                        Text("个人路线库 ›", style = MaterialTheme.typography.labelMedium)
                    }
                    if (community != null) OutlinedButton(modifier = Modifier.weight(1f).defaultMinSize(minHeight = 56.dp), shape = RoundedCornerShape(12.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp), onClick = {
                        communityVisible = true
                        selectTab(AppTab.PROFILE)
                    }) {
                        CommunityEntryIcon(Modifier.size(22.dp))
                        Spacer(Modifier.size(6.dp))
                        Text("社区", style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.size(4.dp))
                        ShanjiBadge("预览")
                    }
                    }
                }
                if (routeLibraryVisible && personalRoutes != null && imports.state.selectedId == null) {
                    PersonalRouteLibrary(personalRoutes, community = community, onOpenRecording = { selectTab(AppTab.RECORD) },
                        onManageArchives = {
                            routeLibraryVisible = false
                            showAllActivities = true
                            imports.select(null)
                            imports.refresh()
                        },
                        archiveExportEnabled = !imports.state.busy && !imports.state.loading &&
                            !imports.state.archiveExportCleanupPending && !imports.state.archiveRestoreCleanupPending &&
                            imports.state.archiveRestorePreview == null,
                        onExportRoutes = { rows ->
                            imports.prepareSelectedRoutesArchive(rows).also { accepted ->
                                if (accepted) {
                                    showAllActivities = true
                                    routeLibraryVisible = false
                                }
                            }
                        },
                        onClose = { routeLibraryVisible = false })
                } else {
                    val selectedActivity = imports.state.activities.firstOrNull { it.activity.id == imports.state.selectedId }
                    libraryStateHolder.SaveableStateProvider("activity-library") {
                        ImportLibrary(imports,
                            recentOnly = !showAllActivities,
                            onChangeHistory = { showAllActivities = !showAllActivities },
                            onSaveRoute = if (personalRoutes != null && selectedActivity != null)
                                { { personalRoutes.copyFromActivity(selectedActivity) } } else null,
                            canSaveRoute = personalRoutes?.state?.let { !it.busy && !it.loading } == true,
                            routeFeedback = personalRoutes?.state?.error ?: personalRoutes?.state?.message,
                            onOpenRoutes = if (personalRoutes != null) { {
                                imports.select(null)
                                showAllActivities = false
                                routeLibraryVisible = true
                                personalRoutes.refresh()
                            } } else null,
                        )
                    }
                }
            } else if (selectedTab == AppTab.MAP) {
                MapScreen(map, imports.state, recording.state, onDeleteActivity = { id, revision, title, selectedId ->
                    imports.deleteActivity(ActivityDeletionTarget(id, revision, title), selectedId)
                })
            } else if (selectedTab == AppTab.RECORD) {
                val latest = imports.state.activities.firstOrNull()
                RecordScreen(recording.state, onRecordAction, onViewHistory = {
                    imports.select(null)
                    routeLibraryVisible = false
                    showAllActivities = true
                    selectTab(AppTab.HOME)
                }, selectedReference = personalRoutes?.state?.selected,
                    onClearReference = personalRoutes?.let { it::clearSelection },
                    onOpenRoutes = personalRoutes?.let { routes -> {
                        imports.select(null)
                        showAllActivities = false
                        routeLibraryVisible = true
                        routes.refresh()
                        selectTab(AppTab.HOME)
                    } },
                    onOpenMap = { selectTab(AppTab.MAP) },
                    latestActivity = latest,
                    historyLoading = imports.state.loading,
                    onOpenLatestActivity = latest?.let { item -> {
                        routeLibraryVisible = false
                        showAllActivities = false
                        imports.select(item.activity.id)
                        selectTab(AppTab.HOME)
                    } },
                )
            } else if (selectedTab == AppTab.PROFILE) {
                if (communityVisible && community != null) {
                    CommunityScreen(community, onBack = { communityVisible = false }, onOpenPersonalRoutes = {
                        communityVisible = false
                        routeLibraryVisible = true
                        personalRoutes?.refresh()
                        selectTab(AppTab.HOME)
                    })
                } else libraryStateHolder.SaveableStateProvider("profile") {
                    ProfileScreen(
                    activityState = imports.state,
                    selectedTheme = settings.theme,
                    onThemeSelected = settings::selectTheme,
                    appearanceRequest = appearanceRequest,
                    onOpenRoutes = personalRoutes?.let { routes -> {
                        imports.select(null)
                        showAllActivities = false
                        routeLibraryVisible = true
                        routes.refresh()
                        selectTab(AppTab.HOME)
                    } },
                    onOpenRecording = { selectTab(AppTab.RECORD) },
                    onOpenCommunity = community?.let { { communityVisible = true } },
                    onManageActivities = {
                        showAllActivities = true
                        imports.select(null)
                        routeLibraryVisible = false
                        selectTab(AppTab.HOME)
                    },
                    )
                }
            } else {
                EmptyConnectionCard(page = page, symbol = selectedTab.symbol)
            }

            Spacer(Modifier.height(24.dp))
            if (selectedTab == AppTab.RECORD) ShanjiDisclosure("使用说明") {
            Text(
                text = when (selectedTab) {
                    AppTab.HOME -> "能力边界"
                    AppTab.MAP -> "地图说明"
                    AppTab.RECORD -> "安全边界"
                    AppTab.PROFILE -> "本机资料"
                },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = when (selectedTab) {
                    AppTab.HOME -> if (routeLibraryVisible && personalRoutes != null && imports.state.selectedId == null)
                        "路线独立于活动保存；选择参考只影响下次新记录，已有活动参考保持。"
                        else "这里只展示本机实际活动；距离、爬升和时长沿用活动分析结果。"
                    AppTab.MAP -> "显示本机路线；可主动定位或开始顺逆向跟随，不会开始记录或保存新轨迹。本机轨迹图没有道路底图，定位与跟随需满足权限和位置质量条件。"
                    AppTab.RECORD -> "定位只会在你主动开始后运行；轨迹和指标来自已确认保存的点，等待中的定位点尚未计入。"
                    AppTab.PROFILE -> "累计值来自本机已保存活动；缺失或部分有效的指标会明确标注。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(28.dp))
            }
        }
    }
}

@Composable
private fun EmptyConnectionCard(page: PageCopy, symbol: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(68.dp)
                    .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = symbol,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(20.dp))
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.tertiaryContainer,
            ) {
                Text(
                    text = "尚未接入",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = page.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = page.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
