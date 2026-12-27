package dev.autohotspot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale


private val DisplayBackground = Color(0xFF102A33)
private val DisplayMuted = Color(0xFFB6CBD0)
private val DisplayRule = Color(0xFF36525B)
private val DisplayConnected = Color(0xFF64DC94)

@Composable internal fun RouterDisplay(state: RouterState, options: Options, openSettings: () -> Unit,
                                     changeSharing: (Sharing, Boolean) -> Unit,
                                     changeCharge: (Boolean) -> Unit) {
    val burnInOffset = rememberBurnInOffset(options.burnInProtection)
    val shiftInset = with(LocalDensity.current) { BurnInPath.RADIUS_PX.toDp() }
    Box(Modifier.fillMaxSize().combinedClickable(
        interactionSource = remember { MutableInteractionSource() }, indication = null,
        onClick = {}, onLongClick = openSettings, onLongClickLabel = "打开设备设置"
    )) {
        // Artwork layer, then a fixed scrim: the panel is a dashboard, so the reads have to
        // win over the picture no matter which part of it happens to sit underneath.
        Image(painterResource(R.drawable.panel_background), contentDescription = null,
            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            0f to Color(0xAA04141C), 0.42f to Color(0x9904141C), 1f to Color(0xE604141C))))
        Surface(Modifier.fillMaxSize(), color = Color.Transparent, contentColor = Color.White) {
        BoxWithConstraints(Modifier.fillMaxSize().displayCutoutPadding().padding(horizontal = 24.dp, vertical = 20.dp).padding(shiftInset)) {
            val landscape = maxWidth > maxHeight
            val compact = landscape && maxHeight < 300.dp * LocalDensity.current.fontScale
            val sharing = if (state.fresh) Sharing.entries.filter { it in state.active }.joinToString(" · ") {
                when (it) { Sharing.WIFI -> "Wi-Fi"; Sharing.USB -> "USB"; Sharing.ETHERNET -> "以太网" }
            }.ifEmpty { "共享未开启" } else if (!options.enabled) "守护已暂停" else "正在连接"
            Column(Modifier.fillMaxSize().offset { burnInOffset }) {
                Column(Modifier.padding(bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    DisplayClock(state.batteryLevel, state.batteryCharging)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(state.operator, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(state.generation, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        SignalBars(state.signal)
                        if (landscape) {
                            Text(sharing, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (state.fresh && Sharing.WIFI in state.active) Text(state.clients?.let { "$it 台设备" } ?: "设备数 —", fontSize = 17.sp)
                        }
                    }
                    if (!landscape) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(sharing, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (state.fresh && Sharing.WIFI in state.active) Text(state.clients?.let { "$it 台设备" } ?: "设备数 —", fontSize = 17.sp)
                    }
                    if (!compact) Text(buildList {
                        add(state.dbm?.let { "$it dBm" } ?: "信号 ${state.signal?.let { "$it/4" } ?: "—"}")
                        add(when { !state.running -> "守护已暂停"; !state.root -> "Root 未连接"; else -> "守护运行中" })
                    }.joinToString("  ·  "), fontSize = 12.sp, color = DisplayMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // Landscape keeps the two single-line rows: four figures per row still fit.
                    // Portrait stacks the same eight figures as a 2 x 4 grid instead of letting
                    // the last cell run off the edge of a 360dp panel.
                    if (!compact && landscape) ResourceLine(state.cpuUsagePercent, state.cpuFreqMhz, state.memUsedMb,
                        state.memTotalMb, state.cpuTempC)
                    if (!compact && landscape) PowerLine(state.batteryVoltageV, state.batteryCurrentMa, state.batteryPowerW,
                        state.batteryTempC, state.batteryCharging)
                    if (!compact && !landscape) TelemetryGrid(state)
                    // The label follows the live plug/current state, not the estimate, so a charging
                    // phone never reads "预计续航" while the number is still pending.
                    if (!compact) EstimateLine(state.estimateTargetMillis,
                        state.batteryCharging || state.estimateCharging || (state.batteryCurrentMa ?: 0) > 0)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(state.cellular.aggregation, fontSize = 12.sp, color = DisplayMuted)
                        Text(state.cellular.bandLine, fontSize = 12.sp, color = DisplayMuted)
                    }
                }
                HorizontalDivider(color = DisplayRule)
                if (landscape) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Rate("↓ 下行", state.down, Modifier.weight(1f).fillMaxHeight())
                        VerticalDivider(Modifier.padding(horizontal = 24.dp).fillMaxHeight(), color = DisplayRule)
                        Rate("↑ 上行", state.up, Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    Rate("↓ 下行", state.down, Modifier.weight(1f).fillMaxWidth())
                    HorizontalDivider(color = DisplayRule)
                    Rate("↑ 上行", state.up, Modifier.weight(1f).fillMaxWidth())
                }
                HorizontalDivider(color = DisplayRule)
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    Sharing.entries.forEach { mode ->
                        val active = state.fresh && mode in state.active
                        val highlighted = active && (mode != Sharing.WIFI || (state.clients ?: 0) > 0)
                        val iconTint = if (highlighted) DisplayConnected else Color.White
                        val iconStatus = when {
                            !state.fresh -> "状态未知"
                            !active -> "未开启"
                            mode == Sharing.WIFI -> state.clients?.let { "$it 台设备" } ?: "设备数未知"
                            else -> "已开启"
                        }
                        val toggle: @Composable () -> Unit = {
                            Switch(mode in options.desired, { changeSharing(mode, it) },
                                modifier = Modifier.semantics { contentDescription = mode.label },
                                colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFF4EC3F0),
                                    checkedThumbColor = Color.White, checkedBorderColor = Color.Transparent,
                                    uncheckedTrackColor = Color(0xEB2C343A), uncheckedBorderColor = Color(0x29FFFFFF),
                                    uncheckedThumbColor = Color.White))
                        }
                        if (landscape) Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
                            SharingIcon(mode, iconTint, iconStatus)
                            toggle()
                        } else Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            // Portrait stacks icon / label / switch, and keeps the wallpaper visible:
                            // no card, no scrim behind the row.
                            SharingIcon(mode, iconTint, iconStatus)
                            Text(mode.label, fontSize = 12.sp, lineHeight = 15.sp, color = Color(0xFFDCE8F2),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            toggle()
                        }
                    }
                    val chargeChecked = options.chargeLimitEnabled && state.charge.supported != false
                    val chargePaused = state.charge.paused && state.batteryCharging
                    val chargeIneffective = chargeChecked
                        && state.charge.controlEffective == false
                        && state.batteryCharging
                    val chargeTint = when {
                        chargePaused || chargeIneffective -> Color(0xFFFFC46B)
                        chargeChecked -> DisplayConnected
                        else -> Color.White
                    }
                    val chargeStatus = when {
                        !chargeChecked -> "未开启"
                        state.charge.supported == false -> "当前机型不支持"
                        chargePaused -> "已暂停充电"
                        chargeChecked && state.charge.controlEffective == false && state.batteryCharging -> "停充未生效"
                        state.batteryCharging -> "充电中"
                        else -> "待机"
                    }
                    val chargeToggle: @Composable () -> Unit = {
                        Switch(chargeChecked, changeCharge,
                            modifier = Modifier.semantics {
                                contentDescription = "智能充电"
                                stateDescription = chargeStatus
                            },
                            colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFF4EC3F0),
                                checkedThumbColor = Color.White, checkedBorderColor = Color.Transparent,
                                uncheckedTrackColor = Color(0xEB2C343A), uncheckedBorderColor = Color(0x29FFFFFF),
                                uncheckedThumbColor = Color.White))
                    }
                    if (landscape) Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
                        ChargeIcon(chargeTint, chargeStatus)
                        chargeToggle()
                    } else Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ChargeIcon(chargeTint, chargeStatus)
                        Text("充电", fontSize = 12.sp, lineHeight = 15.sp, color = Color(0xFFDCE8F2),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        chargeToggle()
                    }
                }
            }
        }
        }
    }
}

@Composable private fun DisplayClock(batteryLevel: Int?, charging: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(System.currentTimeMillis(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(1000L - System.currentTimeMillis() % 1000L)
            }
        }
    }
    val local = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
    val dateFormat = remember { DateTimeFormatter.ofPattern("yyyy/MM/dd EEEE", Locale.SIMPLIFIED_CHINESE) }
    val timeFormat = remember { DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT) }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        val stacked = maxWidth < 280.dp * LocalDensity.current.fontScale
        val date: @Composable (Modifier) -> Unit = { modifier ->
            Text(local.format(dateFormat), fontSize = 14.sp, lineHeight = 18.sp, color = DisplayMuted, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = modifier)
        }
        val time: @Composable () -> Unit = {
            Text(local.format(timeFormat), fontSize = 20.sp, lineHeight = 24.sp, fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium, maxLines = 1)
        }
        if (stacked) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            date(Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                time(); BatteryBadge(batteryLevel, charging)
            }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            date(Modifier.weight(1f)); time(); BatteryBadge(batteryLevel, charging)
        }
    }
}

/**
 * Two telemetry lines sit under the status row: what the SoC is doing, then what the
 * battery is doing. Labels are shortened to the unit's own meaning ("CPU 23%" against
 * "CPU 45.2°C") so four figures still fit one line on a landscape panel, and each value
 * keeps a dim placeholder instead of 0 when the ROM does not expose it.
 */
@Composable private fun ResourceLine(usage: Int?, freqMhz: Int?, usedMb: Int?, totalMb: Int?, cpuTemp: Double?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Metric("CPU", usage?.let { "$it%" } ?: "—", loadTint(usage?.toDouble(), 80.0, 95.0),
            description = usage?.let { "CPU 使用率 $it%" } ?: "CPU 使用率未知")
        Dot()
        Metric("频率", freqMhz?.let { if (it >= 1000) String.format(Locale.ROOT, "%.2f GHz", it / 1000.0) else "$it MHz" } ?: "—",
            description = freqMhz?.let { "CPU 频率 $it 兆赫" } ?: "CPU 频率未知")
        Dot()
        val memory = if (usedMb != null && totalMb != null && totalMb > 0) usedMb * 100 / totalMb else null
        Metric("运存", memory?.let { "$it%" } ?: "—", loadTint(memory?.toDouble(), 85.0, 95.0),
            description = memory?.let { "运存占用 $it%" } ?: "运存未知")
        Dot()
        Metric("CPU", cpuTemp?.let { String.format(Locale.ROOT, "%.1f°C", it) } ?: "—",
            temperatureTint(cpuTemp, 60.0, 70.0), bold = cpuTemp != null && cpuTemp >= 70.0,
            description = cpuTemp?.let { "CPU 温度 $it 摄氏度" } ?: "CPU 温度未知")
    }
}

@Composable private fun PowerLine(voltage: Double?, current: Int?, power: Double?, batteryTemp: Double?, charging: Boolean) {
    val positive = (current ?: 0) > 0
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Metric("电压", voltage?.let { String.format(Locale.ROOT, "%.2f V", it) } ?: "—",
            description = voltage?.let { "电池电压 ${String.format(Locale.ROOT, "%.2f", it)} 伏" } ?: "电压未知")
        Dot()
        Metric("电流", current?.let { String.format(Locale.ROOT, "%+d mA", it) } ?: "—",
            if (positive) DisplayConnected else DisplayMuted,
            description = current?.let { if (it > 0) "充电电流 $it 毫安" else "放电电流 ${-it} 毫安" } ?: "电流未知")
        Dot()
        Metric("功率", power?.let { String.format(Locale.ROOT, "%.2f W", it) } ?: "—",
            if (positive) DisplayConnected else DisplayMuted,
            description = power?.let { "功率 ${String.format(Locale.ROOT, "%.2f", it)} 瓦" } ?: "功率未知")
        Dot()
        Metric("电池", batteryTemp?.let { String.format(Locale.ROOT, "%.1f°C", it) } ?: "—",
            if (charging) DisplayConnected else temperatureTint(batteryTemp, 43.0, 48.0),
            bold = charging || (batteryTemp != null && batteryTemp >= 48.0),
            description = batteryTemp?.let { "电池温度 $it 摄氏度" } ?: "电池温度未知")
    }
}

/**
 * Portrait counterpart of [ResourceLine] + [PowerLine]: the same eight figures laid out as a
 * 2 x 4 grid, so each cell owns half the panel width and the right-most value never crosses
 * the screen edge. Order is chosen so the two CPU readings and the two battery readings line
 * up vertically (CPU / 运存 / 电压 / 功率 on the left).
 */
@Composable private fun TelemetryGrid(state: RouterState) {
    val usedMb = state.memUsedMb
    val totalMb = state.memTotalMb
    val memory = if (usedMb != null && totalMb != null && totalMb > 0) usedMb * 100 / totalMb else null
    val positive = (state.batteryCurrentMa ?: 0) > 0
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            GridMetric("CPU", state.cpuUsagePercent?.toString(), "%", loadTint(state.cpuUsagePercent?.toDouble(), 80.0, 95.0),
                state.cpuUsagePercent?.let { "CPU 使用率 $it%" } ?: "CPU 使用率未知", modifier = Modifier.weight(1f))
            GridMetric("频率", state.cpuFreqMhz?.let { if (it >= 1000) String.format(Locale.ROOT, "%.2f", it / 1000.0) else "$it" },
                if (state.cpuFreqMhz != null && state.cpuFreqMhz >= 1000) "GHz" else "MHz", DisplayMuted,
                state.cpuFreqMhz?.let { "CPU 频率 $it 兆赫" } ?: "CPU 频率未知", modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            GridMetric("运存", memory?.toString(), "%", loadTint(memory?.toDouble(), 85.0, 95.0),
                memory?.let { "运存占用 $it%" } ?: "运存未知", modifier = Modifier.weight(1f))
            val cpuTemp = state.cpuTempC
            GridMetric("CPU 温度", cpuTemp?.let { String.format(Locale.ROOT, "%.1f", it) },
                if (cpuTemp == null) "" else "°C",
                temperatureTint(cpuTemp, 60.0, 70.0),
                cpuTemp?.let { "CPU 温度 $it 摄氏度" } ?: "CPU 温度未知",
                bold = cpuTemp != null && cpuTemp >= 70.0, modifier = Modifier.weight(1f),
                // Say why the cell is empty instead of a bare dash: the usual cause is the
                // thermal nodes being root-only.
                placeholder = if (cpuTemp == null && state.cpuTempReason?.contains("Root", true) == true) "需Root" else "—")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            GridMetric("电压", state.batteryVoltageV?.let { String.format(Locale.ROOT, "%.2f", it) }, "V", DisplayMuted,
                state.batteryVoltageV?.let { "电池电压 ${String.format(Locale.ROOT, "%.2f", it)} 伏" } ?: "电压未知", modifier = Modifier.weight(1f))
            GridMetric("电流", state.batteryCurrentMa?.let { String.format(Locale.ROOT, "%+d", it) }, "mA",
                if (positive) DisplayConnected else DisplayMuted,
                state.batteryCurrentMa?.let { if (it > 0) "充电电流 $it 毫安" else "放电电流 ${-it} 毫安" } ?: "电流未知",
                modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            GridMetric("功率", state.batteryPowerW?.let { String.format(Locale.ROOT, "%.2f", it) }, "W",
                if (positive) DisplayConnected else DisplayMuted,
                state.batteryPowerW?.let { "功率 ${String.format(Locale.ROOT, "%.2f", it)} 瓦" } ?: "功率未知", modifier = Modifier.weight(1f))
            GridMetric("电池温度", state.batteryTempC?.let { String.format(Locale.ROOT, "%.1f", it) }, "°C",
                if (state.batteryCharging) DisplayConnected else temperatureTint(state.batteryTempC, 43.0, 48.0),
                state.batteryTempC?.let { "电池温度 $it 摄氏度" } ?: "电池温度未知",
                bold = state.batteryCharging || (state.batteryTempC != null && state.batteryTempC!! >= 48.0), modifier = Modifier.weight(1f))
        }
    }
}

/**
 * One grid cell: label at the left edge, value + unit hugging the right edge of its half.
 *
 * The caller must hand over a weighted modifier — without it the label's own `weight(1f)`
 * eats the whole row and the second column lands outside the panel.
 */
@Composable private fun GridMetric(label: String, value: String?, unit: String, tint: Color,
                                   description: String?, bold: Boolean = false,
                                   modifier: Modifier = Modifier, placeholder: String = "—") {
    Row(modifier.semantics { contentDescription = description ?: "$label ${value ?: placeholder}" },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, fontSize = 13.sp, lineHeight = 18.sp, color = DisplayMuted, maxLines = 1,
            modifier = Modifier.weight(1f))
        Text(value ?: placeholder, fontSize = 14.5.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace, maxLines = 1,
            color = if (value == null) Color(0xFF6F868C) else tint,
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal)
        Text(unit, fontSize = 10.5.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace, maxLines = 1,
            color = Color(0xFFBFCED4))
    }
}

@Composable private fun Dot() = Text("·", fontSize = 12.sp, color = DisplayRule)

/**
 * Remaining time on its own line, left edge flush with the two rows above it.
 *
 * The monitor hands over a target instant rather than a duration, so the seconds tick down
 * locally instead of stepping two at a time with the poll, and a fresh estimate just moves
 * the target. Label and colour flip with the charging direction; an empty window reads
 * "统计中…" rather than a guess.
 */
@Composable private fun EstimateLine(target: Long?, charging: Boolean) {
    val ticker = produceState(System.currentTimeMillis(), target) {
        if (target == null) return@produceState
        while (true) {
            value = System.currentTimeMillis()
            delay(1000L - System.currentTimeMillis() % 1000L)
        }
    }
    val remaining = target?.let { ((it - ticker.value) / 1000L).coerceAtLeast(0L) }
    val label = if (charging) "预计充满" else "预计续航"
    val reading = remaining?.let {
        String.format(Locale.ROOT, "%d 小时 %02d 分 %02d 秒", it / 3600, it % 3600 / 60, it % 60)
    } ?: "统计中…"
    val description = if (remaining != null) "$label $reading" else "$label 统计中"
    Row(Modifier.semantics { contentDescription = description }, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = 12.sp, lineHeight = 16.sp, color = DisplayMuted, maxLines = 1)
        Text(reading, fontSize = 12.5.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace, maxLines = 1,
            color = when {
                remaining == null -> Color(0xFF8FA8AE)
                charging -> DisplayConnected
                else -> Color(0xFFE4F0F2)
            }, fontWeight = FontWeight.SemiBold)
    }
}

/** Amber near the ceiling, red at it: the panel should shout before the phone throttles. */
private fun loadTint(value: Double?, warm: Double, hot: Double): Color = when {
    value == null -> Color(0xFF6F868C)
    value >= hot -> Color(0xFFFF7B72)
    value >= warm -> Color(0xFFFFC46B)
    else -> DisplayMuted
}

@Composable private fun Metric(label: String, value: String, tint: Color = DisplayMuted,
                              sub: String? = null, bold: Boolean = false, description: String? = null) {
    Row(Modifier.semantics { contentDescription = description ?: "$label $value" },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = 12.sp, lineHeight = 16.sp, color = DisplayMuted, maxLines = 1)
        Text(value, fontSize = 12.5.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace, maxLines = 1,
            color = tint, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal)
        if (sub != null) Text(sub, fontSize = 11.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace,
            maxLines = 1, color = Color(0xFF6F868C))
    }
}

/** Dash for "no data" is deliberately dimmer than any real reading. */
private fun temperatureTint(celsius: Double?, warm: Double, hot: Double): Color = when {
    celsius == null -> Color(0xFF6F868C)
    celsius >= hot -> Color(0xFFFF7B72)
    celsius >= warm -> Color(0xFFFFC46B)
    else -> DisplayMuted
}

/** Amber/red below 20%/10% so a phone serving as a CPE does not die unnoticed. */
private fun batteryTint(level: Int?, charging: Boolean): Color = when {
    charging -> DisplayConnected
    level == null -> DisplayMuted
    level <= 10 -> Color(0xFFFF7B72)
    level <= 20 -> Color(0xFFFFC46B)
    else -> Color.White
}

@Composable private fun BatteryBadge(level: Int?, charging: Boolean) {
    val tint = batteryTint(level, charging)
    val reading = level?.let { "$it%" } ?: "—"
    val description = buildString {
        append(if (level != null) "电量 $level%" else "电量未知")
        if (charging) append("，充电中")
    }
    Row(Modifier.semantics { contentDescription = description }, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(Modifier.size(30.dp, 15.dp)) {
            val capWidth = 2.5.dp.toPx()
            val body = Size(size.width - capWidth - 2.dp.toPx(), size.height)
            val stroke = 1.5.dp.toPx()
            val corner = 3.dp.toPx()
            drawRoundRect(tint, Offset.Zero, body, CornerRadius(corner), style = Stroke(stroke))
            drawRoundRect(tint, Offset(body.width + 2.dp.toPx(), size.height * 0.3f),
                Size(capWidth, size.height * 0.4f), CornerRadius(1.dp.toPx()))
            if (level != null && level > 0) {
                val inset = stroke * 2f
                val inner = Size((body.width - inset * 2) * (level / 100f), body.height - inset * 2)
                if (inner.width > 0f) drawRoundRect(tint, Offset(inset, inset), inner, CornerRadius(1.5.dp.toPx()))
            }
            if (charging) {
                // Bolt is punched out of the fill so it stays legible at panel distance.
                val bolt = Path().apply {
                    moveTo(size.width * 0.42f, size.height * 0.12f); lineTo(size.width * 0.22f, size.height * 0.55f)
                    lineTo(size.width * 0.38f, size.height * 0.55f); lineTo(size.width * 0.31f, size.height * 0.88f)
                    lineTo(size.width * 0.54f, size.height * 0.44f); lineTo(size.width * 0.38f, size.height * 0.44f)
                    close()
                }
                drawPath(bolt, DisplayBackground)
            }
        }
        Text(reading, fontSize = 16.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium,
            color = tint, maxLines = 1)
    }
}
@Composable private fun SharingIcon(mode: Sharing, tint: Color, status: String) {
    Canvas(Modifier.size(28.dp).semantics { contentDescription = "${mode.label}状态"; stateDescription = status }) {
        withTransform({ scale(size.width / 24f, size.height / 24f, Offset.Zero) }) {
            val stroke = 1.8f
            when (mode) {
                Sharing.WIFI -> {
                    drawArc(tint, 225f, 90f, false, Offset(1f, 3f), Size(22f, 22f), style = Stroke(stroke, cap = StrokeCap.Round))
                    drawArc(tint, 225f, 90f, false, Offset(5f, 9f), Size(14f, 14f), style = Stroke(stroke, cap = StrokeCap.Round))
                    drawCircle(tint, 1.6f, Offset(12f, 20f))
                }
                Sharing.USB -> {
                    drawLine(tint, Offset(12f, 21f), Offset(12f, 3f), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(12f, 14f), Offset(6f, 9f), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(12f, 17f), Offset(18f, 12f), stroke, StrokeCap.Round)
                    drawCircle(tint, 2f, Offset(6f, 8f))
                    drawRect(tint, Offset(16f, 8f), Size(4f, 4f))
                    drawPath(Path().apply { moveTo(12f, 1f); lineTo(8.5f, 5.5f); lineTo(15.5f, 5.5f); close() }, tint)
                    drawCircle(tint, 2f, Offset(12f, 21f))
                }
                Sharing.ETHERNET -> {
                    drawRect(tint, Offset(3f, 4f), Size(18f, 14f), style = Stroke(stroke))
                    for (x in listOf(7f, 10f, 13f, 16f)) drawLine(tint, Offset(x, 4f), Offset(x, 9f), stroke)
                    drawLine(tint, Offset(8f, 21f), Offset(16f, 21f), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(12f, 18f), Offset(12f, 21f), stroke)
                }
            }
        }
    }
}
@Composable private fun ChargeIcon(tint: Color, status: String) {
    Canvas(Modifier.size(28.dp).semantics {
        contentDescription = "智能充电"
        stateDescription = status
    }) {
        withTransform({ scale(size.width / 24f, size.height / 24f, Offset.Zero) }) {
            val shield = Path().apply {
                moveTo(12f, 3f)
                lineTo(20f, 6f)
                lineTo(20f, 12f)
                cubicTo(20f, 16.5f, 16.5f, 19.8f, 12f, 21f)
                cubicTo(7.5f, 19.8f, 4f, 16.5f, 4f, 12f)
                lineTo(4f, 6f)
                close()
            }
            drawPath(shield, tint, style = Stroke(width = 1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            val bolt = Path().apply {
                moveTo(13.2f, 7.2f)
                lineTo(9.4f, 12.6f)
                lineTo(11.5f, 12.6f)
                lineTo(10.7f, 16.8f)
                lineTo(14.7f, 11.2f)
                lineTo(12.5f, 11.2f)
                close()
            }
            drawPath(bolt, tint)
        }
    }
}

@Composable private fun SignalBars(level: Int?) {
    Canvas(Modifier.size(44.dp, 28.dp)) {
        for (index in 0..3) {
            val width = size.width / 7
            val height = size.height * (index + 1) / 4
            drawRect(if (level != null && index < level) Color.White else Color.White.copy(alpha = .3f),
                Offset(index * size.width / 4, size.height - height), Size(width, height))
        }
    }
}
// M/s is decimal megabytes per second; keeping the unit fixed avoids a glance-time conversion.
private fun speed(value: Double?): Pair<String, String> =
    (value?.let { String.format(Locale.ROOT, "%.2f", it / 1_000_000) } ?: "—") to "M/s"
@Composable private fun Rate(label: String, value: Double?, modifier: Modifier = Modifier) {
    val rate = speed(value)
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier) {
        val numberSize = minOf(124f, maxWidth.value / (maxOf(rate.first.length, 6) * .62f * scale), maxHeight.value * .5f / scale).coerceAtLeast(6f)
        val labelSize = minOf(20f, maxHeight.value * .18f / scale).coerceAtLeast(6f)
        val gap = minOf(12f, maxHeight.value * .08f).dp
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = DisplayMuted, fontSize = labelSize.sp, lineHeight = (labelSize * 1.15f).sp, modifier = Modifier.weight(1f))
                Text(rate.second, color = Color(0xFFCBDCE3), fontSize = minOf(18f, labelSize).sp, lineHeight = (labelSize * 1.15f).sp)
            }
            Spacer(Modifier.height(gap))
            // Number sits bottom-right, its right edge flush with the M/s above it.
            Text(rate.first, modifier = Modifier.fillMaxWidth(), fontSize = numberSize.sp, lineHeight = (numberSize * 1.1f).sp,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, maxLines = 1, textAlign = TextAlign.End)
        }
    }
}
