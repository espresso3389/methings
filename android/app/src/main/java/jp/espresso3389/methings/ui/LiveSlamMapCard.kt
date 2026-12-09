package jp.espresso3389.methings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.espresso3389.methings.MethingsApp
import jp.espresso3389.methings.device.ArSlamSnapshot
import jp.espresso3389.methings.device.MiniSlamEngine
import jp.espresso3389.methings.ui.theme.MethingsColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

@Composable
fun LiveSlamMapCard(
    app: MethingsApp,
    modifier: Modifier = Modifier,
) {
    val liveMap by app.toolRegistry.slamEngine.liveMap.collectAsState()
    val arState by app.toolRegistry.arCoreSlam.liveState.collectAsState()
    val liveLogs by app.toolRegistry.scriptEngine.liveLogs.collectAsState()
    var expanded by remember { mutableStateOf(true) }

    val hasData = arState.running || liveMap.cells.size > 1 || liveMap.trail.size > 1
    if (!hasData) return

    val statusColor = when {
        arState.tippedOver || arState.bumpDetected -> MethingsColors.Coral
        arState.running && arState.trackingState == "TRACKING" -> MethingsColors.Emerald
        arState.running -> MethingsColors.Amber
        else -> MethingsColors.Cyan
    }

    Surface(
        color = MethingsColors.Surface,
        border = BorderStroke(
            1.dp,
            if (arState.tippedOver) MethingsColors.Coral else MethingsColors.CyanBorder
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = if (arState.running) "LIVE ARCore SLAM" else "SLAM MAP",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                        ),
                        color = MethingsColors.TextPrimary,
                    )
                    Spacer(Modifier.width(6.dp))
                    val badgeText = when {
                        arState.tippedOver -> "TIPPED!"
                        arState.bumpDetected -> "BUMP (${arState.bumpSide ?: "hit"})!"
                        arState.running && arState.egoMaskedCells > 0 -> "${arState.trackingState} #${arState.frameCount} Ego:-${arState.egoMaskedCells}"
                        arState.running -> "${arState.trackingState} #${arState.frameCount}"
                        else -> "${liveMap.cells.size} cells"
                    }
                    Surface(
                        color = statusColor.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = statusColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { app.toolRegistry.slamEngine.reset() },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            Icons.Default.DeleteOutline,
                            contentDescription = "Clear map",
                            tint = MethingsColors.TextMuted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        tint = MethingsColors.TextSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Telemetry row: Pose + Depth clearance
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val poseText = if (arState.running) {
                    String.format(
                        "(%.2f,%.2f)m %d° %.2fm/s",
                        liveMap.robotX,
                        liveMap.robotY,
                        liveMap.robotYawDeg.toInt(),
                        arState.speedMps,
                    )
                } else {
                    String.format(
                        "Pos(%.2f, %.2f)m  Yaw %d°",
                        liveMap.robotX,
                        liveMap.robotY,
                        liveMap.robotYawDeg.toInt(),
                    )
                }
                Text(
                    text = poseText,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    ),
                    color = MethingsColors.TextSecondary,
                )

                if (arState.running && (arState.leftMinM != null || arState.centerMinM != null || arState.rightMinM != null)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        DepthPill("L", arState.leftMinM)
                        DepthPill("C", arState.centerMinM)
                        DepthPill("R", arState.rightMinM)
                    }
                } else if (arState.running) {
                    Text(
                        text = "Depth: N/A",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = MethingsColors.Amber,
                    )
                } else {
                    val visited = liveMap.cells.values.count { it == MiniSlamEngine.CellState.VISITED }
                    val obs = liveMap.cells.values.count { it == MiniSlamEngine.CellState.OBSTACLE }
                    Text(
                        text = "V:$visited  X:$obs",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                        ),
                        color = MethingsColors.TextMuted,
                    )
                }
            }

            if (expanded) {
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(210.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MethingsColors.TerminalBg)
                        .border(1.dp, MethingsColors.Border, RoundedCornerShape(10.dp))
                ) {
                    LiveSlamCanvas(
                        map = liveMap,
                        arState = arState,
                        modifier = Modifier.fillMaxSize(),
                    )

                    // North indicator top-right
                    Text(
                        text = "N ↑",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = MethingsColors.TextMuted,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp),
                    )

                    // Subtle legend bottom-left
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LegendDot(Color(0xFF147280), "Visited")
                        LegendDot(Color(0xFF233248), "Free")
                        LegendDot(Color(0xFFEF4444), "Obs")
                        if (liveMap.frontier?.hasFrontier == true) {
                            LegendDot(MethingsColors.Amber, "Target")
                        }
                    }
                }

                // Real-time streaming action log ticker from run_script
                if (liveLogs.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(MethingsColors.TerminalBg)
                            .border(1.dp, MethingsColors.Border, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        val recent = liveLogs.takeLast(3)
                        recent.forEachIndexed { idx, line ->
                            val isLatest = idx == recent.lastIndex
                            val upper = line.uppercase()
                            val lineColor = when {
                                !isLatest -> MethingsColors.TextMuted
                                upper.contains("BUMP") || upper.contains("STALL") || upper.contains("TIPPED") -> MethingsColors.Coral
                                upper.contains("DODGE") || upper.contains("TURN") || upper.contains("NULL") -> MethingsColors.Amber
                                upper.contains("FWD") || upper.contains("CRUISE") -> MethingsColors.Emerald
                                else -> MethingsColors.Cyan
                            }
                            Text(
                                text = if (isLatest) "▸ $line" else "  $line",
                                maxLines = 1,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = if (isLatest) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = lineColor,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DepthPill(label: String, distM: Double?) {
    val color = when {
        distM == null -> MethingsColors.TextMuted
        distM < 0.45 -> MethingsColors.Coral
        distM < 0.85 -> MethingsColors.Amber
        else -> MethingsColors.Emerald
    }
    val text = if (distM != null) String.format("%s:%.2f", label, distM) else "$label:--"
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        color = color,
    )
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(3.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
            ),
            color = MethingsColors.TextMuted,
        )
    }
}

@Composable
private fun LiveSlamCanvas(
    map: MiniSlamEngine.LiveMapSnapshot,
    arState: ArSlamSnapshot,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        val cellM = map.cellSizeM

        var minX = map.robotX - 0.85
        var maxX = map.robotX + 0.85
        var minY = map.robotY - 0.85
        var maxY = map.robotY + 0.85

        for (cell in map.cells.keys) {
            val wx = cell.gx * cellM
            val wy = cell.gy * cellM
            minX = min(minX, wx - cellM)
            maxX = max(maxX, wx + cellM)
            minY = min(minY, wy - cellM)
            maxY = max(maxY, wy + cellM)
        }
        map.frontier?.takeIf { it.hasFrontier }?.let { f ->
            minX = min(minX, f.targetX - cellM)
            maxX = max(maxX, f.targetX + cellM)
            minY = min(minY, f.targetY - cellM)
            maxY = max(maxY, f.targetY + cellM)
        }

        val padPx = 16.dp.toPx()
        val spanX = max(1.6, maxX - minX)
        val spanY = max(1.6, maxY - minY)
        val scale = min((w - padPx * 2f) / spanX.toFloat(), (h - padPx * 2f) / spanY.toFloat())
        val cxWorld = (minX + maxX) / 2.0
        val cyWorld = (minY + maxY) / 2.0

        fun toScreen(wx: Double, wy: Double): Offset {
            val sx = w / 2f + ((wx - cxWorld) * scale).toFloat()
            val sy = h / 2f - ((wy - cyWorld) * scale).toFloat()
            return Offset(sx, sy)
        }

        // Subtle 1.0m grid lines
        val gridLineColor = Color(0xFF151C28)
        val startX = kotlin.math.floor(minX).toInt()
        val endX = kotlin.math.ceil(maxX).toInt()
        for (gx in startX..endX) {
            val p1 = toScreen(gx.toDouble(), minY)
            val p2 = toScreen(gx.toDouble(), maxY)
            drawLine(gridLineColor, p1, p2, strokeWidth = 1f)
        }
        val startY = kotlin.math.floor(minY).toInt()
        val endY = kotlin.math.ceil(maxY).toInt()
        for (gy in startY..endY) {
            val p1 = toScreen(minX, gy.toDouble())
            val p2 = toScreen(maxX, gy.toDouble())
            drawLine(gridLineColor, p1, p2, strokeWidth = 1f)
        }

        // Occupancy cells
        val cellPx = (cellM * scale).toFloat().coerceAtLeast(4f)
        val halfCell = cellPx / 2f
        val inset = (cellPx * 0.08f).coerceAtMost(2f)
        val corner = CornerRadius(3f, 3f)

        for ((cell, state) in map.cells) {
            val center = toScreen(cell.gx * cellM, cell.gy * cellM)
            val fillColor = when (state) {
                MiniSlamEngine.CellState.VISITED -> Color(0xFF105460)
                MiniSlamEngine.CellState.FREE -> Color(0xFF1D293B)
                MiniSlamEngine.CellState.OBSTACLE -> Color(0xFFDC2626)
                MiniSlamEngine.CellState.UNKNOWN -> continue
            }
            drawRoundRect(
                color = fillColor,
                topLeft = Offset(center.x - halfCell + inset, center.y - halfCell + inset),
                size = Size((cellPx - inset * 2f).coerceAtLeast(2f), (cellPx - inset * 2f).coerceAtLeast(2f)),
                cornerRadius = corner,
            )
        }

        // Robot trail
        if (map.trail.size >= 2) {
            val path = Path()
            map.trail.forEachIndexed { idx, (tx, ty) ->
                val pt = toScreen(tx, ty)
                if (idx == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
            }
            drawPath(
                path = path,
                color = MethingsColors.Cyan.copy(alpha = 0.85f),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }

        // Frontier target
        map.frontier?.takeIf { it.hasFrontier }?.let { f ->
            val rPt = toScreen(map.robotX, map.robotY)
            val fPt = toScreen(f.targetX, f.targetY)
            drawLine(
                color = MethingsColors.Amber.copy(alpha = 0.45f),
                start = rPt,
                end = fPt,
                strokeWidth = 1.5.dp.toPx(),
            )
            drawCircle(
                color = MethingsColors.Amber,
                radius = 5.dp.toPx(),
                center = fPt,
                style = Stroke(width = 2.dp.toPx()),
            )
        }

        // Landmarks
        for (lm in map.landmarks) {
            val pt = toScreen(lm.x, lm.y)
            drawCircle(
                color = MethingsColors.Emerald,
                radius = 4.dp.toPx(),
                center = pt,
            )
        }

        // Live ARCore Depth clearance rays from robot
        val robotPos = toScreen(map.robotX, map.robotY)
        if (arState.running) {
            val rays = listOf(
                Pair(-24.0, arState.leftMinM),
                Pair(0.0, arState.centerMinM),
                Pair(24.0, arState.rightMinM),
            )
            for ((offsetDeg, distM) in rays) {
                if (distM == null) continue
                val clamped = distM.coerceIn(0.15, 2.5)
                val rad = (map.robotYawDeg + offsetDeg) * PI / 180.0
                val endPt = toScreen(
                    map.robotX + sin(rad) * clamped,
                    map.robotY + cos(rad) * clamped,
                )
                val rayColor = when {
                    distM < 0.45 -> MethingsColors.Coral.copy(alpha = 0.75f)
                    distM < 0.85 -> MethingsColors.Amber.copy(alpha = 0.65f)
                    else -> MethingsColors.Emerald.copy(alpha = 0.55f)
                }
                drawLine(
                    color = rayColor,
                    start = robotPos,
                    end = endPt,
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawCircle(color = rayColor, radius = 2.5.dp.toPx(), center = endPt)
            }
        }

        // Robot heading arrow (yaw=0 -> up / -Y on screen, yaw=90 -> right / +X)
        val yawRad = map.robotYawDeg * PI / 180.0
        val fwdX = sin(yawRad).toFloat()
        val fwdY = -cos(yawRad).toFloat()
        val rightX = cos(yawRad).toFloat()
        val rightY = sin(yawRad).toFloat()
        val rLen = 8.dp.toPx()
        val rWid = 5.5.dp.toPx()

        val tip = Offset(robotPos.x + fwdX * rLen, robotPos.y + fwdY * rLen)
        val backLeft = Offset(robotPos.x - fwdX * (rLen * 0.65f) - rightX * rWid, robotPos.y - fwdY * (rLen * 0.65f) - rightY * rWid)
        val backRight = Offset(robotPos.x - fwdX * (rLen * 0.65f) + rightX * rWid, robotPos.y - fwdY * (rLen * 0.65f) + rightY * rWid)

        val arrow = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(backRight.x, backRight.y)
            lineTo(backLeft.x, backLeft.y)
            close()
        }
        drawPath(arrow, color = Color.White)
        drawPath(arrow, color = MethingsColors.Cyan, style = Stroke(width = 1.5.dp.toPx()))
    }
}
