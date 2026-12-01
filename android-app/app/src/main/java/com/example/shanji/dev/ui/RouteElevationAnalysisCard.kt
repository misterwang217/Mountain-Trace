package com.example.shanji.dev.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.data.MapConsentRepository
import com.example.shanji.dev.ui.map.*
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

// Keep enum ordinals stable for saved selection; display and gestures use distance order.
internal val elevationRangeOptions = ElevationRange.entries.sortedBy { it.metres ?: Double.POSITIVE_INFINITY }

internal fun adjacentElevationRange(range: ElevationRange, direction: Int): ElevationRange =
    elevationRangeOptions[(elevationRangeOptions.indexOf(range) + direction).coerceIn(elevationRangeOptions.indices)]

internal fun elevationRangeLabel(range: ElevationRange): String = range.metres?.let {
    if (it < 1000.0) "${it.toInt()} m" else String.format(Locale.ROOT, "%.0f km", it / 1000.0)
} ?: "全程"

@Composable
internal fun RouteElevationAnalysisCard(analysis: RouteElevationAnalysis, identity: String, compact: Boolean = false,
    initialOnline: Boolean = compact, summaryContent: (@Composable () -> Unit)? = null) {
    val context = LocalContext.current
    var online by rememberSaveable(identity) { mutableStateOf(initialOnline) }
    var onlineFailure by remember(identity) { mutableStateOf(false) }
    var localTerrain by rememberSaveable(identity) { mutableStateOf(true) }
    var localTerrainRetry by remember(identity) { mutableIntStateOf(0) }
    var terrainState by remember(identity) { mutableStateOf(LocalTerrainUiState("本地地形已关闭。")) }
    var sdkLatitude by rememberSaveable(identity) { mutableDoubleStateOf(Double.NaN) }
    var sdkLongitude by rememberSaveable(identity) { mutableDoubleStateOf(Double.NaN) }
    var sdkZoom by rememberSaveable(identity) { mutableFloatStateOf(14f) }
    var sdkFit by rememberSaveable(identity) { mutableIntStateOf(0) }
    var sdkFocus by remember(identity) { mutableIntStateOf(0) }
    var sdkTerrainFit by remember(identity) { mutableIntStateOf(0) }
    var sdkTerrainAreaRequest by remember(identity) { mutableIntStateOf(0) }
    var sdkTerrainAreaTarget by remember(identity) { mutableStateOf<ElevationTerrainArea?>(null) }
    var terrainDetails by rememberSaveable(identity) { mutableStateOf(false) }
    var selectedSegment by rememberSaveable(identity) { mutableIntStateOf(-1) }
    var selectedIndex by rememberSaveable(identity) { mutableIntStateOf(-1) }
    var selectedFraction by rememberSaveable(identity) { mutableDoubleStateOf(0.0) }
    var rawGpsCurve by rememberSaveable(identity) { mutableStateOf(false) }
    val calculationCurve = !rawGpsCurve
    val curveTitle = if (rawGpsCurve) "原始GPS海拔" else if (analysis.usesBarometricElevation) "气压相对高度" else "GPS海拔（平滑）"
    var rangeIndex by rememberSaveable(identity) { mutableIntStateOf(ElevationRange.FULL.ordinal) }
    var centerM by rememberSaveable(identity) { mutableDoubleStateOf(0.0) }
    var mapScale by rememberSaveable(identity) { mutableFloatStateOf(1f) }
    var mapX by rememberSaveable(identity) { mutableFloatStateOf(0f) }
    var mapY by rememberSaveable(identity) { mutableFloatStateOf(0f) }
    var mapSize by remember { mutableStateOf(IntSize.Zero) }
    val preparedGeometry by produceState<Pair<RouteElevationAnalysis, ElevationMapGeometry>?>(null, analysis) {
        value = null
        value = withContext(Dispatchers.Default) { analysis to ElevationMapGeometry(analysis) }
    }
    val geometry = preparedGeometry?.takeIf { it.first === analysis }?.second
    val onlineAllowed = AMapConfiguration.hasKey(context) && MapConsentRepository(context).isAccepted()
    val preparedSdk by produceState<Pair<RouteElevationAnalysis, AMapElevationGeometry>?>(null, analysis, online, onlineAllowed) {
        value = null
        if (online && onlineAllowed) {
            try {
                AMapConfiguration.initializeAfterConsent(context)
                if (AMapConfiguration.canCreateMap(context)) {
                    value = withContext(Dispatchers.Default) {
                        analysis to AMapElevationGeometry(analysis) { AMapCoordinateAdapter.convert(context, it) }
                    }
                } else { onlineFailure = true; online = false }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { onlineFailure = true; online = false }
        }
    }
    val sdkGeometry = preparedSdk?.takeIf { it.first === analysis }?.second
    val showOnline = online && onlineAllowed
    if (geometry == null) {
        Text("正在准备交互地形图…", style = MaterialTheme.typography.bodySmall)
        return
    }
    val selected = analysis.positionOnSegment(selectedSegment, selectedIndex, selectedFraction)
    val range = if (selected == null) ElevationRange.FULL else ElevationRange.entries[rangeIndex.coerceIn(0, ElevationRange.entries.lastIndex)]
    val window = remember(analysis, centerM, range) { analysis.window(centerM, range) }
    val metrics = remember(analysis, window) { analysis.metrics(window) }
    val curve = remember(analysis, window, calculationCurve) { analysis.profile(window, calculation = calculationCurve) }
    val viewport = ElevationMapViewport(mapScale, mapX, mapY)
    fun updateViewport(value: ElevationMapViewport) { mapScale = value.scale; mapX = value.x; mapY = value.y }
    fun select(value: ElevationPosition, fromMap: Boolean) {
        selectedSegment = value.segmentOrdinal; selectedIndex = value.startPointIndex; selectedFraction = value.fraction
        if (fromMap) {
            if (selected == null) rangeIndex = ElevationRange.ONE_KM.ordinal
            centerM = value.distanceM
        }
        else if (!showOnline && mapSize.width > 0 && mapSize.height > 0) {
            updateViewport(viewport.reveal(geometry.screen(value.coordinate, viewport, mapSize),
                mapSize.width.toFloat(), mapSize.height.toFloat()))
        }
    }
    fun changeRange(index: Int) {
        val next = index.coerceIn(0, ElevationRange.entries.lastIndex)
        if (selected == null && next != ElevationRange.FULL.ordinal) return
        rangeIndex = next
        centerM = selected?.distanceM ?: analysis.totalDistanceM / 2
    }
    val rangeControls: @Composable () -> Unit = {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    elevationRangeOptions.chunked(4).forEach { row ->
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        row.forEach { option ->
            val index = option.ordinal
            TextButton(onClick = { changeRange(index) }, enabled = selected != null || index == ElevationRange.FULL.ordinal,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
                colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                    containerColor = if (range.ordinal == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (range.ordinal == index) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant),
                contentPadding = PaddingValues(horizontal = 2.dp)) {
                Text(elevationRangeLabel(option), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    }
    }
    }
    val showDetails = !compact
    if (showDetails) {
    Text("海拔详情", style = MaterialTheme.typography.titleLarge)
    if (onlineFailure) Text("在线地图暂不可用，已切回本机轨迹图；当前选点与海拔范围保留。", style = MaterialTheme.typography.bodySmall)
    ShanjiDisclosure("地图与地形设置") {
    Text(if (showOnline) "在线地图底图；轨迹仅转换用于显示，原坐标与海拔统计保持。" else "本机 WGS84 轨迹图，无道路底图。图形为局部形状近似，仅用于地形辅助判断。", style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { onlineFailure = false; online = !showOnline }, enabled = showOnline || onlineAllowed) {
        Text(if (showOnline) "切换本机轨迹图" else "查看在线地图底图")
    }
    if (!onlineAllowed) Text("在线地图需先在地图页完成隐私同意并配置地图；本机轨迹图和海拔分析可离线使用。", style = MaterialTheme.typography.bodySmall)
    if (onlineAllowed) OfflineMapEntry()
    TerrainPackageImportRow(analysis) { localTerrainRetry++ }
    if (showOnline) {
        TextButton(onClick = { localTerrain = !localTerrain }) {
            Text(if (localTerrain) "关闭本地地形" else "显示本地地形")
        }
        if (localTerrain) {
            terrainState.packageName?.let { Text("地形数据：$it", style = MaterialTheme.typography.bodySmall) }
            Text(terrainState.message, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { sdkTerrainFit++ },
                enabled = terrainState.zoomRange != null && sdkGeometry != null && sdkLatitude.isFinite()) {
                Text("查看地形（适配比例尺）")
            }
            terrainState.zoomRange?.let {
                Text("地形支持${it.minimum}—${it.maximum}级；适配时以选中位置为中心，未选点时参考全程。查看完整路线可用“地图全图”。", style = MaterialTheme.typography.bodySmall)
            }
            terrainState.areas.forEach { area ->
                TextButton(onClick = { sdkTerrainAreaTarget = area; sdkTerrainAreaRequest++ },
                    enabled = sdkGeometry != null && sdkLatitude.isFinite()) {
                    Text("查看地形包范围：${area.name}")
                }
            }
            if (terrainState.areas.isNotEmpty()) Text("只移动地图，不改变路线选点或海拔范围；返回路线可点“地图全图”。", style = MaterialTheme.typography.bodySmall)
            if (terrainState.canRetry) TextButton(onClick = { localTerrainRetry++ }) { Text("重试地形加载") }
            TextButton(onClick = { terrainDetails = !terrainDetails }) { Text(if (terrainDetails) "收起地形来源与说明" else "地形来源与说明") }
            if (terrainDetails) {
                Text("仅在数据包覆盖范围内显示；地形高程用于底图，不替代轨迹原海拔及爬升统计。", style = MaterialTheme.typography.bodySmall)
                terrainState.attribution?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
    }
    TextButton(onClick = {
        if (showOnline) {
            sdkLatitude = Double.NaN; sdkLongitude = Double.NaN
            sdkFit++ // A full-route request during geometry preparation must override the old saved camera.
        } else updateViewport(ElevationMapViewport())
    }) {
        Text("全图")
    }
    TextButton(onClick = {
        selected?.let {
            if (showOnline) sdkFocus++
            else updateViewport(viewport.center(geometry.screen(it.coordinate, viewport, mapSize),
                mapSize.width.toFloat(), mapSize.height.toFloat()))
        }
    }, enabled = selected != null && (if (showOnline) sdkGeometry != null && sdkLatitude.isFinite() else mapSize.width > 0 && mapSize.height > 0)) {
        Text("选中位置")
    }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 680.dp
        val map: @Composable (Modifier) -> Unit = { modifier ->
            if (showOnline) {
                if (sdkGeometry == null) Box(modifier.height(if (compact && !showDetails) 212.dp else 250.dp)) { Text("正在准备在线轨迹…") }
                else {
                    val highlighted = remember(geometry, window) { geometry.windowEdges(window) }
                    AMapSurface(track = null, elevation = AMapElevationState(sdkGeometry, geometry.drawEdges,
                        highlighted, window, selected, sdkFit,
                        if (sdkLatitude.isFinite() && sdkLongitude.isFinite()) ElevationSdkCamera(sdkLatitude, sdkLongitude, sdkZoom) else null,
                        { sdkLatitude = it.latitude; sdkLongitude = it.longitude; sdkZoom = it.zoom },
                        { select(it, true) }, focusRequest = sdkFocus,
                        terrainFitRequest = sdkTerrainFit, terrainZoom = if (localTerrain) terrainState.zoomRange else null,
                        terrainAreaRequest = sdkTerrainAreaRequest, terrainAreaTarget = sdkTerrainAreaTarget,
                        terrainAreas = if (localTerrain) terrainState.areas else emptyList()),
                        localTerrainEnabled = localTerrain, localTerrainRetryId = localTerrainRetry,
                        onLocalTerrainState = { terrainState = it },
                        onFailure = { onlineFailure = true; online = false }, modifier = modifier.height(if (compact && !showDetails) 212.dp else 250.dp)
                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)))
                }
            } else ElevationRouteMap(analysis, geometry, window, selected, viewport,
                    modifier.height(if (compact && !showDetails) 212.dp else 250.dp)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).onSizeChanged { mapSize = it }, ::updateViewport) { select(it, true) }
        }
        val chart: @Composable (Modifier) -> Unit = { modifier ->
            androidx.compose.material3.Surface(modifier,
                shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                border = if (compact) androidx.compose.foundation.BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant) else null,
                color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(if (compact) 10.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (compact) "海拔" else "高度曲线", style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium)
                if (showDetails) Text(curveTitle, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                if (showDetails) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { rawGpsCurve = false }, enabled = rawGpsCurve) { Text("平滑趋势") }
                    TextButton(onClick = { rawGpsCurve = true }, enabled = !rawGpsCurve) { Text("原始GPS") }
                }
                if (showDetails && analysis.usesBarometricElevation && calculationCurve) Text("每段起点为0米；暂停前后分开绘制，不能比较两段绝对高度。", style = MaterialTheme.typography.bodySmall)
                if (showDetails) { Text("点击或横向拖动选点 · 距离范围", style = MaterialTheme.typography.bodySmall)
                rangeControls() }
                ElevationDistanceChart(analysis, curve, window, selected, calculationCurve, curveTitle, !showDetails, Modifier.fillMaxWidth().height(if (showDetails) 280.dp else 104.dp),
                    { select(it, false) }, { changeRange(adjacentElevationRange(range, it).ordinal) })
            }
            }
        }
        if (wide && !compact) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            map(Modifier.weight(1f)); chart(Modifier.weight(1f))
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            map(Modifier.fillMaxWidth()); summaryContent?.invoke(); chart(Modifier.fillMaxWidth())
        }
    }
    if (showDetails) {
    Text(if (selected == null) "地图：起终点标注显示轨迹原始海拔；点击路线选择路段。"
        else "橙色为选中路段：%.2f—%.2f km，长度 %.2f km；选中位置不是手机实时位置。".format(Locale.ROOT,
            window.startM / 1000, window.endM / 1000, window.lengthM / 1000), style = MaterialTheme.typography.bodySmall)
    Text("查看 %.2f—%.2f km · 路段长度 %.2f km".format(Locale.ROOT, window.startM / 1000, window.endM / 1000, metrics.lengthM / 1000), style = MaterialTheme.typography.bodySmall)
    if (range.metres != null && range.metres!! >= analysis.totalDistanceM) Text("本档位超过路线长度，显示全程。", style = MaterialTheme.typography.bodySmall)
    if (selected == null) Text("尚未选点，当前显示全程分析；先点击图上轨迹或点击、拖动海拔图，再选择局部范围。", style = MaterialTheme.typography.bodySmall)
    else {
        Text(if (analysis.usesBarometricElevation) "该点气压相对高度 ${elevationNumber(selected.calculationElevationM, "m")}（以本段起点为基准，非海拔测量值）"
            else "该点统计分析海拔 ${elevationNumber(selected.calculationElevationM, "m")}（平滑值，非测量值）", style = MaterialTheme.typography.bodySmall)
        Text("再次点击地图轨迹会移动窗口中心，并保留当前范围。", style = MaterialTheme.typography.bodySmall)
    }
    if (analysis.knownElevationCount == 0 && !analysis.usesBarometricElevation) Text("海拔数据暂不可用；保留路线选择，不生成海拔或坡度。")
    Text(if (analysis.usesBarometricElevation) "爬升／下降来源：完整气压观测的相对变化；可切换查看原始GPS海拔。气压也可能受环境影响，估计不保证准确。"
        else "爬升／下降来源：GPS海拔估计；没有完整可用的气压数据。", style = MaterialTheme.typography.bodySmall)
    ElevationMetricsGrid(listOf(
        "选中里程" to (selected?.let { elevationDistanceLabel(it.distanceM, window.endM) } ?: "尚未选点"),
        "选点显示高度" to (selected?.let { elevationNumber(if (calculationCurve) it.calculationElevationM else it.rawElevationM, "m") } ?: "尚未选点"),
        "选点原始海拔" to (selected?.let { elevationNumber(it.rawElevationM, "m") } ?: "尚未选点"),
        "本段估计爬升" to elevationNumber(metrics.ascentM, "m"),
        "本段估计下降" to elevationNumber(metrics.descentM, "m"),
        "平均绝对坡度" to elevationNumber(metrics.meanAbsoluteGradePercent, "%"),
        "路段长度" to elevationNumber(metrics.lengthM / 1000, "km"),
    ))
    Text("有效海拔覆盖 ${elevationNumber(metrics.coverageRatio?.times(100), "%")}", style = MaterialTheme.typography.bodySmall)
    if (analysis.suspectStartCount > 0) Text(
        "有 ${analysis.suspectStartCount} 段起点的定位变化较大，后续点较集中，可能存在起步漂移，也可能是真实移动。请结合实际情况检查轨迹；原始记录未改变。",
        style = MaterialTheme.typography.bodySmall)
    if (analysis.geometryBreakCount > 0) Text(
        "轨迹有 ${analysis.geometryBreakCount} 处不连续，不连续处的路段及高度变化没有计入分析；爬升和下降不一定反映全程。",
        style = MaterialTheme.typography.bodySmall)
    ShanjiDisclosure("高度来源与计算说明") {
    Text("默认曲线对统计源高度额外做距离尺度平滑，仅用于展示整体趋势；放大距离窗口可看更多细节，可切换原始GPS折线。选点读数、爬升和坡度仍来自原分析，不从展示曲线重算；爬升／下降估计在平滑后，累计变化达到3米才确认方向，反向变化达到3米才确认转折，未达阈值的起伏可能不计。局部估计按出现新高／新低的路段累计；坡度仍按平滑海拔计算。端点突变也可能被平滑，持续定位漂移仍会影响结果；分析不替代原活动统计。", style = MaterialTheme.typography.bodySmall)
    Text("双指张开：图表查看距离扩大一档，地图可见范围扩大；地图拖动、缩放不改变分析窗口。", style = MaterialTheme.typography.bodySmall)
    }
}

}

private fun elevationNumber(value: Double?, unit: String): String = value?.let { String.format(Locale.ROOT, "%.1f %s", it, unit) } ?: "暂无有效数据"

@Composable
private fun ElevationMetricsGrid(values: List<Pair<String, String>>) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 360.dp && LocalDensity.current.fontScale <= 1.15f) 3 else 2
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            values.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { (label, value) ->
                        Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(value, style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ElevationRouteMap(analysis: RouteElevationAnalysis, geometry: ElevationMapGeometry,
    window: ElevationWindow, selected: ElevationPosition?, viewport: ElevationMapViewport, modifier: Modifier,
    onViewport: (ElevationMapViewport) -> Unit, onSelect: (ElevationPosition) -> Unit) {
    val currentViewport by rememberUpdatedState(viewport)
    val currentOnViewport by rememberUpdatedState(onViewport)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val primary = MaterialTheme.colorScheme.primary
    val accent = Color(0xFFFF8200)
    val background = MaterialTheme.colorScheme.surfaceVariant
    val labelColor = MaterialTheme.colorScheme.onSurface
    val labelBackground = MaterialTheme.colorScheme.surface
    val density = LocalDensity.current
    val labelPaint = remember(density, labelColor) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = labelColor.toArgb(); textSize = with(density) { 13.sp.toPx() }
        }
    }
    val highlightEdges = remember(geometry, window) { geometry.windowEdges(window) }
    Canvas(modifier.clipToBounds().background(background).semantics { contentDescription = "可交互本机轨迹图，无道路底图" }
        .pointerInput(geometry) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var multi = false
                val mapGesture = ElevationMapSelectionGesture(viewConfiguration.touchSlop)
                if (down.isConsumed) mapGesture.cancel()
                val downFinal = awaitPointerEvent(PointerEventPass.Final)
                if (downFinal.changes.any { it.id == down.id && it.isConsumed }) mapGesture.cancel()
                var event = awaitPointerEvent()
                do {
                    var consumedHere = false
                    if (event.changes.any { it.isConsumed }) mapGesture.cancel()
                    if (!mapGesture.cancelled && event.changes.count { it.pressed } >= 2) {
                        multi = true
                        val pan = event.calculatePan()
                        currentOnViewport(currentViewport.transform(event.calculateZoom(), event.calculateCentroid(), pan, size.width.toFloat(), size.height.toFloat()))
                        event.changes.forEach { it.consume() }
                        consumedHere = true
                    } else {
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change != null && !multi) {
                            if (mapGesture.update(change.position - down.position, change.isConsumed) && change.pressed) {
                                val delta = change.position - change.previousPosition
                                currentOnViewport(currentViewport.copy(x = currentViewport.x + delta.x, y = currentViewport.y + delta.y))
                                change.consume()
                                consumedHere = true
                            }
                        }
                    }
                    val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                    if (!consumedHere && finalEvent.changes.any { it.isConsumed }) mapGesture.cancel()
                    if (event.changes.none { it.pressed }) break
                    event = awaitPointerEvent()
                } while (true)
                if (mapGesture.canTap && !multi) geometry.hit(down.position, currentViewport, size, 22.dp.toPx())?.let { currentOnSelect(it) }
            }
        }) {
        val dimensions = IntSize(size.width.toInt(), size.height.toInt())
        fun point(coordinate: Wgs84Coordinate) = geometry.screen(coordinate, viewport, dimensions)
        geometry.drawEdges.forEach { edge ->
            drawLine(Color.White, point(edge.first.coordinate), point(edge.second.coordinate), 5.dp.toPx())
            drawLine(primary, point(edge.first.coordinate), point(edge.second.coordinate), 2.dp.toPx())
        }
        if (selected != null) highlightEdges.forEach { edge ->
            val a = edge.first; val b = edge.second
            val length = b.distanceM - a.distanceM
            val from = if (length <= 0) 0.0 else ((window.startM - a.distanceM) / length).coerceIn(0.0, 1.0)
            val to = if (length <= 0) 1.0 else ((window.endM - a.distanceM) / length).coerceIn(0.0, 1.0)
            val start = point(a.coordinate); val end = point(b.coordinate)
            val fromPoint = start + (end - start) * from.toFloat(); val toPoint = start + (end - start) * to.toFloat()
            drawLine(Color.White, fromPoint, toPoint, 7.dp.toPx())
            drawLine(accent, fromPoint, toPoint, 4.dp.toPx())
        }
        analysis.samples.firstOrNull()?.let { drawCircle(Color(0xFF2B8B4B), 5.dp.toPx(), point(it.coordinate)) }
        analysis.samples.lastOrNull()?.let { drawCircle(Color(0xFFBC4B46), 5.dp.toPx(), point(it.coordinate)) }
        selected?.let { drawCircle(accent, 7.dp.toPx(), point(it.coordinate)) }
        fun label(coordinate: Wgs84Coordinate, text: String, below: Boolean = false) {
            val anchor = point(coordinate)
            if (anchor.x !in 0f..size.width || anchor.y !in 0f..size.height) return
            val rows = text.lines()
            val width = rows.maxOf { labelPaint.measureText(it) } + 12.dp.toPx()
            val height = rows.size * labelPaint.fontSpacing + 8.dp.toPx()
            val x = (anchor.x + 9.dp.toPx()).coerceIn(0f, (size.width - width).coerceAtLeast(0f))
            val y = (if (below) anchor.y + 9.dp.toPx() else anchor.y - height - 9.dp.toPx())
                .coerceIn(0f, (size.height - height).coerceAtLeast(0f))
            drawRoundRect(labelBackground.copy(alpha = 0.94f), Offset(x, y), androidx.compose.ui.geometry.Size(width, height),
                androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()))
            rows.forEachIndexed { index, row -> drawIntoCanvas {
                it.nativeCanvas.drawText(row, x + 6.dp.toPx(), y + 4.dp.toPx() - labelPaint.ascent() + index * labelPaint.fontSpacing, labelPaint)
            } }
        }
        analysis.samples.firstOrNull()?.let { label(it.coordinate, elevationEndpointLabel("起点", it.rawElevationM)) }
        analysis.samples.lastOrNull()?.let { label(it.coordinate, elevationEndpointLabel("终点", it.rawElevationM), below = true) }
        selected?.let { label(it.coordinate, elevationSelectionLabel(it)) }
    }
}

@Composable
private fun ElevationDistanceChart(analysis: RouteElevationAnalysis, curve: List<List<ElevationPosition>>,
    window: ElevationWindow, selected: ElevationPosition?, calculation: Boolean, sourceTitle: String, minimal: Boolean, modifier: Modifier,
    onSelect: (ElevationPosition) -> Unit, onRangeGesture: (Int) -> Unit) {
    val currentWindow by rememberUpdatedState(window)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentOnRange by rememberUpdatedState(onRangeGesture)
    fun height(position: ElevationPosition) = if (calculation) position.calculationElevationM else position.rawElevationM
    val heights = curve.flatten().mapNotNull { height(it) }
    val displayPaths = remember(curve, calculation, window) {
        curve.flatMap { source ->
            val points = source.mapNotNull { p -> height(p)?.let { ElevationDisplayPoint(p.distanceM, it) } }
            if (calculation) elevationTrendPaths(points, window.lengthM) else listOf(points)
        }
    }
    val scale = elevationVerticalScale(heights)
    val low = scale.first; val high = scale.second
    val primary = MaterialTheme.colorScheme.primary
    val accent = if (minimal) primary else Color(0xFFFF8200)
    val axis = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
    val labelColor = if (minimal) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    val bubbleColor = if (minimal) primary else MaterialTheme.colorScheme.surface
    val bubbleTextColor = if (minimal) MaterialTheme.colorScheme.onPrimary else labelColor
    val density = LocalDensity.current
    val labelPaint = remember(density, labelColor, minimal) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = labelColor.toArgb()
            textSize = with(density) { (if (minimal) 10.sp else 13.sp).toPx() }
        }
    }
    val lowLabel = String.format(Locale.ROOT, "%.1f", low)
    val highLabel = String.format(Locale.ROOT, "%.1f", high)
    val bubblePaint = remember(labelPaint, bubbleTextColor) {
        android.graphics.Paint(labelPaint).apply { color = bubbleTextColor.toArgb() }
    }
    val leftInset = if (minimal) maxOf(
        labelPaint.measureText(String.format(Locale.ROOT, "%.0f m", low)),
        labelPaint.measureText(String.format(Locale.ROOT, "%.0f m", high))) + with(density) { 6.dp.toPx() }
        else maxOf(with(density) { 44.dp.toPx() },
        maxOf(labelPaint.measureText(lowLabel), labelPaint.measureText(highLabel)) + with(density) { 8.dp.toPx() })
    val rightInset = with(density) { (if (minimal) 4.dp else 12.dp).toPx() }
    val currentLeftInset by rememberUpdatedState(leftInset)
    Column(modifier) {
        if (!minimal || heights.isEmpty()) Text(if (heights.isEmpty()) "高度数据暂不可用" else "$sourceTitle（米） · 纵轴跨度${elevationNumber(high - low, "m")}", style = MaterialTheme.typography.bodySmall)
        if (!minimal && heights.isNotEmpty()) Text("源高度起伏 ${elevationNumber(heights.max() - heights.min(), "m")} · " + if (calculation) "趋势已平滑，选点显示源高度" else "原始折线，未做展示平滑", style = MaterialTheme.typography.labelSmall)
        Canvas(Modifier.fillMaxWidth().weight(1f).clipToBounds().semantics { contentDescription = "按累计距离选择的交互高度图，$sourceTitle，纵轴${elevationNumber(low, "m")}至${elevationNumber(high, "m")}" }
            .pointerInput(analysis) {
                fun selectAt(x: Float) {
                    val distance = ElevationChartAxis(size.width.toFloat(), currentLeftInset, rightInset).distanceAt(x, currentWindow)
                    analysis.positionAtDistance(distance)?.let { currentOnSelect(it) }
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var multi = false
                    val selectionGesture = ElevationChartSelectionGesture(viewConfiguration.touchSlop)
                    if (down.isConsumed) selectionGesture.cancel()
                    val downFinal = awaitPointerEvent(PointerEventPass.Final)
                    if (downFinal.changes.any { it.id == down.id && it.isConsumed }) selectionGesture.cancel()
                    val rangeGesture = ElevationRangeGesture()
                    var event = awaitPointerEvent()
                    do {
                        var consumedHere = false
                        if (event.changes.count { it.pressed } >= 2) {
                            multi = true
                            selectionGesture.cancel()
                            val step = rangeGesture.update(event.calculateZoom())
                            if (step != 0) currentOnRange(step)
                            event.changes.forEach { it.consume() }
                            consumedHere = true
                        } else if (!multi) {
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change != null && selectionGesture.update(change.position - down.position, change.isConsumed) && change.pressed) {
                                selectAt(change.position.x); change.consume(); consumedHere = true
                            }
                        }
                        val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                        if (!consumedHere && finalEvent.changes.any { it.isConsumed }) selectionGesture.cancel()
                        if (event.changes.none { it.pressed }) break
                        event = awaitPointerEvent()
                    } while (true)
                    if (!multi && selectionGesture.canTap) selectAt(down.position.x)
                }
            }) {
            val horizontal = ElevationChartAxis(size.width, leftInset, rightInset)
            val top = maxOf(32.dp.toPx(), labelPaint.fontSpacing + 14.dp.toPx())
            val bottom = (size.height - (labelPaint.fontSpacing + 10.dp.toPx())).coerceAtLeast(top + 1f)
            fun x(distance: Double) = horizontal.xAt(distance, window)
            fun y(height: Double) = top + ((high - height) / (high - low)).toFloat() * (bottom - top)
            if (heights.isNotEmpty()) for (index in 0..(if (minimal) 2 else 4)) {
                val height = low + (high - low) * index / (if (minimal) 2 else 4)
                val py = y(height)
                drawLine(axis.copy(alpha = if (minimal) 0.12f else 0.15f), Offset(horizontal.left, py), Offset(horizontal.right, py), 0.5.dp.toPx(),
                    pathEffect = if (minimal) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null)
                val label = String.format(Locale.ROOT, if (minimal) "%.0f m" else "%.1f", height)
                drawIntoCanvas { it.nativeCanvas.drawText(label, horizontal.left - 6.dp.toPx() - labelPaint.measureText(label),
                    py - (labelPaint.ascent() + labelPaint.descent()) / 2, labelPaint) }
            }
            val divisions = if (!minimal && horizontal.length >= 300.dp.toPx()) 4 else 2
            for (index in 0..divisions) {
                val fraction = index.toFloat() / divisions
                val px = horizontal.x(fraction)
                if (!minimal) drawLine(axis.copy(alpha = 0.15f), Offset(px, top), Offset(px, bottom), 1.dp.toPx())
                val label = elevationDistanceValue(window.startM + window.lengthM * fraction, window.endM)
                val labelX = (px - labelPaint.measureText(label) / 2).coerceIn(0f, (size.width - labelPaint.measureText(label)).coerceAtLeast(0f))
                drawIntoCanvas { it.nativeCanvas.drawText(label, labelX, bottom + 5.dp.toPx() - labelPaint.ascent(), labelPaint) }
            }
            drawLine(axis, Offset(horizontal.left, top), Offset(horizontal.left, bottom), 1.dp.toPx())
            drawLine(axis, Offset(horizontal.left, bottom), Offset(horizontal.right, bottom), 1.dp.toPx())
            displayPaths.forEach { points ->
                if (points.size == 1) points.first().let { drawCircle(primary, 2.dp.toPx(), Offset(x(it.distanceM), y(it.heightM))) }
                if (points.size >= 2) {
                    val line = Path().apply {
                        moveTo(x(points.first().distanceM), y(points.first().heightM))
                        if (calculation) elevationDisplayCubics(points).forEach { c ->
                            cubicTo(x(c.control1.distanceM), y(c.control1.heightM),
                                x(c.control2.distanceM), y(c.control2.heightM), x(c.to.distanceM), y(c.to.heightM))
                        } else points.drop(1).forEach { lineTo(x(it.distanceM), y(it.heightM)) }
                    }
                    if (calculation) {
                        val area = Path().apply {
                            addPath(line)
                            lineTo(x(points.last().distanceM), bottom)
                            lineTo(x(points.first().distanceM), bottom)
                            close()
                        }
                        val fillTop = if (minimal) heights.maxOrNull()?.let(::y)?.coerceAtMost(bottom - 1f) ?: top else top
                        val fillColors = if (minimal) listOf(Color(0xFF4F9865).copy(alpha = 0.48f), Color(0xFFB9DDBB).copy(alpha = 0.06f))
                            else listOf(primary.copy(alpha = 0.16f), primary.copy(alpha = 0.02f))
                        drawPath(area, Brush.verticalGradient(fillColors, fillTop, bottom))
                    }
                    drawPath(line, primary, style = Stroke(width = (if (minimal) 2.dp else 3.dp).toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        join = androidx.compose.ui.graphics.StrokeJoin.Round))
                }
            }
            selected?.takeIf { it.distanceM in window.startM..window.endM }?.let {
                val px = x(it.distanceM)
                drawLine(accent, Offset(px, top), Offset(px, bottom), 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())))
                height(it)?.let { height ->
                    if (minimal) drawCircle(bubbleTextColor, 5.dp.toPx(), Offset(px, y(height)))
                    drawCircle(accent, (if (minimal) 3.5.dp else 4.dp).toPx(), Offset(px, y(height)))
                }
                val label = height(it)?.let { h -> elevationDistanceLabel(it.distanceM, window.endM) + " · " + (if (calculation && !minimal) "源高 " else "") + elevationNumber(h, "m") } ?: "高度缺失"
                val bubbleWidth = bubblePaint.measureText(label) + 16.dp.toPx()
                val bubbleX = (px - bubbleWidth / 2).coerceIn(0f, (size.width - bubbleWidth).coerceAtLeast(0f))
                drawRoundRect(bubbleColor, Offset(bubbleX, 0f), androidx.compose.ui.geometry.Size(bubbleWidth, top - 4.dp.toPx()), androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()))
                drawIntoCanvas { canvas -> canvas.nativeCanvas.drawText(label, bubbleX + 8.dp.toPx(),
                    (top - 4.dp.toPx() - bubblePaint.ascent() - bubblePaint.descent()) / 2, bubblePaint) }
            }
        }
        Text(if (minimal && analysis.usesBarometricElevation && calculation) "气压相对高度 · " + if (window.endM < 1000.0) "距离（米）" else "距离（公里）" else if (window.endM < 1000.0) "累计距离（米）" else "累计距离（公里）", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(androidx.compose.ui.Alignment.End))
    }
}

/** One shared plot transform for the drawn curve and touch selection, including the axis gutter. */
internal class ElevationChartAxis(width: Float, leftInset: Float, rightInset: Float) {
    val left = leftInset.coerceIn(0f, (width - 1f).coerceAtLeast(0f))
    val right = (width - rightInset).coerceAtLeast(left + 1f)
    val length = right - left
    fun x(fraction: Float) = left + fraction.coerceIn(0f, 1f) * length
    fun fraction(x: Float) = ((x - left) / length).coerceIn(0f, 1f)
    fun distanceAt(x: Float, window: ElevationWindow) = window.startM + window.lengthM * fraction(x)
    fun xAt(distance: Double, window: ElevationWindow): Float {
        val span = window.lengthM.takeIf { it > 0.0 } ?: 1.0
        return x(((distance - window.startM) / span).toFloat())
    }
}

/** Map pan accepts either axis, but a parent claim cancels the entire gesture. */
internal class ElevationMapSelectionGesture(private val slop: Float) {
    var cancelled = false
        private set
    private var moved = false
    val canTap: Boolean get() = !cancelled && !moved
    fun cancel() { cancelled = true }
    fun update(displacement: Offset, consumed: Boolean): Boolean {
        if (consumed || !displacement.x.isFinite() || !displacement.y.isFinite()) cancel()
        if (cancelled) return false
        if (displacement.getDistance() > slop) moved = true
        return moved
    }
}

/** A vertical scroll, parent claim, or multi-touch gesture must never fall through to tap. */
internal class ElevationChartSelectionGesture(private val slop: Float) {
    private var blocked = false
    private var moved = false
    val canTap: Boolean get() = !blocked && !moved
    fun cancel() { blocked = true }
    fun update(displacement: Offset, consumed: Boolean): Boolean {
        if (consumed || !displacement.x.isFinite() || !displacement.y.isFinite()) blocked = true
        if (blocked) return false
        if (displacement.getDistance() > slop) {
            moved = true
            if (abs(displacement.x) <= abs(displacement.y)) blocked = true
        }
        return moved && !blocked
    }
}

/** One discrete chart range change per two-finger gesture, including after finger-count changes. */
internal class ElevationRangeGesture {
    private var accumulated = 1f
    private var switched = false
    fun update(zoom: Float): Int {
        if (switched || !zoom.isFinite() || zoom <= 0f) return 0
        accumulated *= zoom
        val direction = when { accumulated >= 1.18f -> 1; accumulated <= 1f / 1.18f -> -1; else -> 0 }
        if (direction != 0) switched = true
        return direction
    }
}

/** Independent local-map transform. Expansion deliberately increases visible world range. */
internal data class ElevationMapViewport(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    fun center(point: Offset, width: Float, height: Float): ElevationMapViewport =
        if (width <= 0f || height <= 0f) this
        else copy(x = x + width / 2 - point.x, y = y + height / 2 - point.y)
    fun transform(zoom: Float, centroid: Offset, pan: Offset, width: Float, height: Float): ElevationMapViewport {
        if (!zoom.isFinite() || zoom <= 0f || width <= 0f || height <= 0f) return this
        val next = (scale / zoom).coerceIn(0.15f, 32f)
        val ratio = next / scale
        val anchor = centroid - Offset(width / 2, height / 2)
        return ElevationMapViewport(next, anchor.x - (anchor.x - x) * ratio + pan.x,
            anchor.y - (anchor.y - y) * ratio + pan.y)
    }
    fun reveal(point: Offset, width: Float, height: Float): ElevationMapViewport {
        val margin = 24f
        val dx = when { point.x < margin -> margin - point.x; point.x > width - margin -> width - margin - point.x; else -> 0f }
        val dy = when { point.y < margin -> margin - point.y; point.y > height - margin -> height - margin - point.y; else -> 0f }
        return if (abs(dx) + abs(dy) == 0f) this else copy(x = x + dx, y = y + dy)
    }
}

/** Indexed original geometry for hit tests; drawing reduction never supplies selection identities. */
internal class ElevationMapGeometry(private val analysis: RouteElevationAnalysis) {
    private val firstLongitude = analysis.samples.firstOrNull()?.coordinate?.longitudeDeg ?: 0.0
    private fun longitude(value: Double) = ((value - firstLongitude + 540) % 360) - 180
    private val minLat = analysis.samples.minOfOrNull { it.coordinate.latitudeDeg } ?: 0.0
    private val maxLat = analysis.samples.maxOfOrNull { it.coordinate.latitudeDeg } ?: minLat
    private val minLon = analysis.samples.minOfOrNull { longitude(it.coordinate.longitudeDeg) } ?: 0.0
    private val maxLon = analysis.samples.maxOfOrNull { longitude(it.coordinate.longitudeDeg) } ?: minLon
    private val cosine = cos(Math.toRadians((minLat + maxLat) / 2))
    private val span = maxOf(maxLat - minLat, (maxLon - minLon) * cosine, 1e-9)
    private val edges = analysis.geometryEdges
    private val grid = HashMap<Int, MutableList<Int>>()
    val drawEdges: List<Pair<ElevationSample, ElevationSample>> = reducedEdges(0, edges.size)
    init {
        edges.forEachIndexed { index, edge ->
            val a = normalized(edge.from.coordinate); val b = normalized(edge.to.coordinate)
            val steps = maxOf(1, kotlin.math.ceil(maxOf(abs(a.x - b.x), abs(a.y - b.y)) * 64).toInt())
            var previousKey = Int.MIN_VALUE
            for (i in 0..steps) {
                val p = a + (b - a) * (i.toFloat() / steps)
                val key = key((p.x * 64).toInt().coerceIn(0, 63), (p.y * 64).toInt().coerceIn(0, 63))
                if (key != previousKey) grid.getOrPut(key) { ArrayList() }.add(index)
                previousKey = key
            }
        }
    }
    private fun key(x: Int, y: Int) = y * 64 + x
    private fun normalized(coordinate: Wgs84Coordinate) = Offset(
        (0.5 + (longitude(coordinate.longitudeDeg) - (minLon + maxLon) / 2) * cosine / span).toFloat(),
        (0.5 - (coordinate.latitudeDeg - (minLat + maxLat) / 2) / span).toFloat())
    private fun base(size: IntSize) = min(size.width, size.height).coerceAtLeast(1) * 0.86f
    fun screen(coordinate: Wgs84Coordinate, viewport: ElevationMapViewport, size: IntSize): Offset =
        (normalized(coordinate) - Offset(0.5f, 0.5f)) * (base(size) * viewport.scale) +
            Offset(size.width / 2f + viewport.x, size.height / 2f + viewport.y)

    fun hit(screen: Offset, viewport: ElevationMapViewport, size: IntSize, tolerancePx: Float): ElevationPosition? {
        val factor = base(size) * viewport.scale
        val target = (screen - Offset(size.width / 2f + viewport.x, size.height / 2f + viewport.y)) / factor + Offset(0.5f, 0.5f)
        val radius = tolerancePx / factor
        val candidates = HashSet<Int>()
        val x0 = kotlin.math.floor((target.x - radius) * 64).toInt().coerceAtLeast(0)
        val x1 = kotlin.math.ceil((target.x + radius) * 64).toInt().coerceAtMost(63)
        val y0 = kotlin.math.floor((target.y - radius) * 64).toInt().coerceAtLeast(0)
        val y1 = kotlin.math.ceil((target.y + radius) * 64).toInt().coerceAtMost(63)
        if (x0 > x1 || y0 > y1) return null
        for (x in x0..x1) for (y in y0..y1) grid[key(x, y)]?.let { candidates.addAll(it) }
        var bestDistance = radius
        var best: ElevationPosition? = null
        // Stable edge order resolves overlapping outward/return tracks without coordinate lookups.
        for (index in candidates.sorted()) {
            val edge = edges[index]
            val a = normalized(edge.from.coordinate); val b = normalized(edge.to.coordinate)
            val delta = b - a
            val denominator = delta.x * delta.x + delta.y * delta.y
            val t = if (denominator == 0f) 0f else (((target.x - a.x) * delta.x + (target.y - a.y) * delta.y) / denominator).coerceIn(0f, 1f)
            val p = a + delta * t
            val distance = hypot(target.x - p.x, target.y - p.y)
            if (distance < bestDistance) {
                bestDistance = distance
                best = analysis.positionOnSegment(edge.from.segmentOrdinal, edge.from.pointIndex, t.toDouble())
            }
        }
        return best
    }
    fun windowEdges(window: ElevationWindow): List<Pair<ElevationSample, ElevationSample>> {
        fun bound(distance: Double, end: Boolean): Int {
            var low = 0; var high = edges.size
            while (low < high) {
                val middle = (low + high) ushr 1
                val before = if (end) edges[middle].from.distanceM <= distance else edges[middle].to.distanceM < distance
                if (before) low = middle + 1 else high = middle
            }
            return low
        }
        return reducedEdges(bound(window.startM, false), bound(window.endM, true))
    }
    private fun reducedEdges(start: Int, end: Int): List<Pair<ElevationSample, ElevationSample>> {
        val output = ArrayList<Pair<ElevationSample, ElevationSample>>()
        val stride = maxOf(1, (end - start + 1535) / 1536)
        var index = start
        while (index < end) {
            val first = edges[index]
            var last = index
            while (last + 1 < min(index + stride, end) && edges[last].to == edges[last + 1].from) last++
            output += first.from to edges[last].to
            index = last + 1
        }
        return output
    }
}
