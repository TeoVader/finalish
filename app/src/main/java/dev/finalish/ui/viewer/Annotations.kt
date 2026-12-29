package dev.finalish.ui.viewer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.core.graphics.toColorInt
import dev.finalish.core.network.AppJson
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

enum class DrawTool(val wire: String, @androidx.annotation.StringRes val labelRes: Int) {
    Pen("pen", dev.finalish.R.string.viewer_tool_pen),
    Line("line", dev.finalish.R.string.viewer_tool_line),
    Arrow("arrow", dev.finalish.R.string.viewer_tool_arrow),
    Rect("rect", dev.finalish.R.string.viewer_tool_rect),
    Ellipse("ellipse", dev.finalish.R.string.viewer_tool_ellipse),
}

/** One annotation shape. Coordinates are normalized to the media frame (0..1). */
@Immutable
data class Shape(
    val tool: DrawTool,
    val color: Color,
    val size: Float,
    val points: List<Offset>, // pen: all points; others: [start, end]
)

/**
 * Frame-accurate visibility check for a comment's annotation/anchor at [positionMs].
 * Allows a ±0.5 frame tolerance (minimum 16 ms) so 1 ms seek/rounding drift never hides an annotation.
 */
internal fun isCommentVisibleAt(
    positionMs: Long,
    commentStartMs: Long,
    durationFrames: Int?,
    fps: Double,
): Boolean {
    val f = fps.coerceAtLeast(1.0)
    val halfFrameMs = (500.0 / f).toLong().coerceAtLeast(16L)
    val durationMs = ((durationFrames ?: 0).coerceAtLeast(0) * 1000.0 / f).toLong()
    val start = (commentStartMs - halfFrameMs).coerceAtLeast(0L)
    val end = commentStartMs + durationMs + halfFrameMs
    return positionMs in start..end
}

/**
 * Ramer-Douglas-Peucker simplification for normalized freehand strokes.
 * Reduces dense touch streams by ~70–85% while keeping smooth curves intact.
 */
internal fun simplifyRdp(points: List<Offset>, epsilon: Float = RDP_EPSILON): List<Offset> {
    if (points.size <= 2) return points
    val keep = BooleanArray(points.size)
    keep[0] = true
    keep[points.lastIndex] = true
    val stack = ArrayDeque<Pair<Int, Int>>()
    stack.addLast(0 to points.lastIndex)
    while (stack.isNotEmpty()) {
        val (start, end) = stack.removeLast()
        if (end - start <= 1) continue
        val a = points[start]
        val b = points[end]
        var maxDist = -1f
        var maxIdx = start
        for (i in (start + 1) until end) {
            val d = perpendicularDistance(points[i], a, b)
            if (d > maxDist) {
                maxDist = d
                maxIdx = i
            }
        }
        if (maxDist > epsilon) {
            keep[maxIdx] = true
            stack.addLast(start to maxIdx)
            stack.addLast(maxIdx to end)
        }
    }
    return points.filterIndexed { i, _ -> keep[i] }
}

private fun perpendicularDistance(p: Offset, a: Offset, b: Offset): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val lenSq = dx * dx + dy * dy
    if (lenSq <= 1e-12f) return hypot(p.x - a.x, p.y - a.y)
    val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
    val projX = a.x + t * dx
    val projY = a.y + t * dy
    return hypot(p.x - projX, p.y - projY)
}

/** Default RDP tolerance in normalized 0..1 coordinates (~2.5 px on a 1000 px frame). */
private const val RDP_EPSILON = 0.0025f

/** Number of segments used when serializing an ellipse as a closed V4-compatible pen stroke. */
private const val ELLIPSE_SEGMENTS = 32

/** Samples a closed loop of normalized points along the ellipse bounded by [a] and [b]. */
internal fun sampleEllipsePoints(a: Offset, b: Offset, segments: Int = ELLIPSE_SEGMENTS): List<Offset> {
    val cx = (a.x + b.x) * 0.5f
    val cy = (a.y + b.y) * 0.5f
    val rx = abs(b.x - a.x) * 0.5f
    val ry = abs(b.y - a.y) * 0.5f
    if (rx < 1e-6f && ry < 1e-6f) return listOf(Offset(cx.coerceIn(0f, 1f), cy.coerceIn(0f, 1f)))
    return List(segments + 1) { i ->
        val theta = 2.0 * kotlin.math.PI * i / segments
        Offset(
            (cx + rx * cos(theta).toFloat()).coerceIn(0f, 1f),
            (cy + ry * sin(theta).toFloat()).coerceIn(0f, 1f),
        )
    }
}

/**
 * Frame.io stores on-screen drawings as a stringified JSON array, e.g.
 * `[{"tool":"rect","color":"#F22237","size":8,"x":0.27,"y":0.12,"w":0.31,"h":0.53,...}]`.
 * The parser is deliberately tolerant so drawings made in other clients still render.
 */
object AnnotationCodec {

    fun decode(raw: String?): List<Shape> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { AppJson.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el -> runCatching { decodeShape(el.jsonObject) }.getOrNull() }
    }

    private fun decodeShape(o: JsonObject): Shape? {
        val toolName = o["tool"]?.jsonPrimitive?.content?.lowercase() ?: return null
        val tool = when (toolName) {
            "rect", "rectangle", "box" -> DrawTool.Rect
            "circle", "ellipse", "oval" -> DrawTool.Ellipse
            "arrow" -> DrawTool.Arrow
            "line" -> DrawTool.Line
            "pen", "freehand", "brush", "draw", "path" -> DrawTool.Pen
            else -> return null
        }
        val color = parseColor(o["color"]?.jsonPrimitive?.content)
        val size = o["size"]?.jsonPrimitive?.floatOrNull ?: 8f
        fun f(k: String) = o[k]?.jsonPrimitive?.floatOrNull
        val points: List<Offset> = when (tool) {
            DrawTool.Pen -> penPoints(o)
            DrawTool.Line -> if (f("x1") != null) {
                listOf(
                    Offset(f("x1")!!, f("y1") ?: return null),
                    Offset(f("x2") ?: return null, f("y2") ?: return null),
                )
            } else {
                val x = f("x") ?: return null
                val y = f("y") ?: return null
                listOf(Offset(x, y), Offset(x + (f("w") ?: 0f), y + (f("h") ?: 0f)))
            }
            DrawTool.Ellipse -> {
                val x = f("x")
                val y = f("y")
                if (x != null && y != null) {
                    val w = f("w") ?: (f("rx")?.let { it * 2f }) ?: (f("r")?.let { it * 2f }) ?: 0f
                    val h = f("h") ?: (f("ry")?.let { it * 2f }) ?: (f("r")?.let { it * 2f }) ?: 0f
                    listOf(Offset(x, y), Offset(x + w, y + h))
                } else {
                    val cx = f("cx") ?: return null
                    val cy = f("cy") ?: return null
                    val rx = f("rx") ?: f("r") ?: return null
                    val ry = f("ry") ?: f("r") ?: rx
                    listOf(Offset(cx - rx, cy - ry), Offset(cx + rx, cy + ry))
                }
            }
            else -> {
                val x = f("x") ?: return null
                val y = f("y") ?: return null
                val w = f("w") ?: 0f
                val h = f("h") ?: 0f
                listOf(Offset(x, y), Offset(x + w, y + h))
            }
        }
        if (points.isEmpty()) return null
        return Shape(tool, color, size, points)
    }

    private fun penPoints(o: JsonObject): List<Offset> {
        o["points"]?.let { p ->
            return p.jsonArray.mapNotNull { pt ->
                when (pt) {
                    is JsonObject -> {
                        val x = pt["x"]?.jsonPrimitive?.floatOrNull
                        val y = pt["y"]?.jsonPrimitive?.floatOrNull
                        if (x != null && y != null) Offset(x, y) else null
                    }
                    is JsonArray -> {
                        val x = pt.getOrNull(0)?.jsonPrimitive?.floatOrNull
                        val y = pt.getOrNull(1)?.jsonPrimitive?.floatOrNull
                        if (x != null && y != null) Offset(x, y) else null
                    }
                    else -> null
                }
            }
        }
        val xs = o["xs"]?.jsonArray?.mapNotNull { it.jsonPrimitive.floatOrNull }
        val ys = o["ys"]?.jsonArray?.mapNotNull { it.jsonPrimitive.floatOrNull }
        if (xs != null && ys != null) return xs.zip(ys) { x, y -> Offset(x, y) }
        return emptyList()
    }

    fun encode(shapes: List<Shape>): String? {
        if (shapes.isEmpty()) return null
        val arr = buildJsonArray {
            shapes.forEach { s ->
                val pts = if (s.tool == DrawTool.Pen) simplifyRdp(s.points) else s.points
                if (pts.isEmpty()) return@forEach
                val minX = pts.minOf { it.x }
                val minY = pts.minOf { it.y }
                val maxX = pts.maxOf { it.x }
                val maxY = pts.maxOf { it.y }
                add(buildJsonObject {
                    put("tool", if (s.tool == DrawTool.Ellipse) DrawTool.Pen.wire else s.tool.wire)
                    put("color", hex(s.color))
                    put("size", s.size)
                    when (s.tool) {
                        DrawTool.Pen -> {
                            put("x", minX); put("y", minY); put("w", maxX - minX); put("h", maxY - minY)
                            put("ix", pts.first().x); put("iy", pts.first().y)
                            // Frame.io stores freehand strokes as parallel coordinate arrays.
                            put("xs", buildJsonArray { pts.forEach { add(JsonPrimitive(it.x)) } })
                            put("ys", buildJsonArray { pts.forEach { add(JsonPrimitive(it.y)) } })
                        }
                        DrawTool.Rect -> {
                            put("x", minX); put("y", minY); put("w", maxX - minX); put("h", maxY - minY)
                            put("ix", pts[0].x); put("iy", pts[0].y)
                            put("radius", 8)
                        }
                        DrawTool.Ellipse -> {
                            // Frame.io V4 only accepts pen/line/arrow/rect; serialize ellipses as a closed
                            // sampled pen loop so Web and iOS render them cleanly without 422 rejections.
                            val ellipsePts = sampleEllipsePoints(pts.first(), pts.last())
                            val eMinX = ellipsePts.minOf { it.x }
                            val eMinY = ellipsePts.minOf { it.y }
                            val eMaxX = ellipsePts.maxOf { it.x }
                            val eMaxY = ellipsePts.maxOf { it.y }
                            put("x", eMinX); put("y", eMinY); put("w", eMaxX - eMinX); put("h", eMaxY - eMinY)
                            put("ix", ellipsePts.first().x); put("iy", ellipsePts.first().y)
                            put("xs", buildJsonArray { ellipsePts.forEach { add(JsonPrimitive(it.x)) } })
                            put("ys", buildJsonArray { ellipsePts.forEach { add(JsonPrimitive(it.y)) } })
                        }
                        DrawTool.Line -> {
                            // Lines use endpoint coordinates (validated by the V4 API).
                            put("x1", pts.first().x); put("y1", pts.first().y)
                            put("x2", pts.last().x); put("y2", pts.last().y)
                        }
                        DrawTool.Arrow -> {
                            val a = pts.first()
                            val b = pts.last()
                            put("x", a.x); put("y", a.y); put("w", b.x - a.x); put("h", b.y - a.y)
                            put("ix", a.x); put("iy", a.y)
                        }
                    }
                })
            }
        }
        return if (arr.isEmpty()) null else arr.toString()
    }

    private fun hex(c: Color) = String.format("#%06X", c.toArgb() and 0xFFFFFF)

    private fun parseColor(s: String?): Color = runCatching {
        Color((s ?: "#F22237").toColorInt())
    }.getOrDefault(Color(0xFFF22237))
}

/** Stroke width scales on the shorter side so 16:9 and 9:16 video have matching visual thickness. */
private fun DrawScope.strokeWidth(sizeSpec: Float) =
    (sizeSpec / 1000f * min(size.width, size.height)).coerceIn(2f, 18f)

fun DrawScope.drawShape(s: Shape) = drawStrokePoints(s.tool, s.color, s.size, s.points, reusablePath = null)

private fun DrawScope.drawStrokePoints(
    tool: DrawTool,
    color: Color,
    sizeSpec: Float,
    points: List<Offset>,
    reusablePath: Path?,
    strokeCache: StrokeCache? = null,
) {
    if (points.isEmpty()) return
    val w = size.width
    val h = size.height
    val sw = strokeWidth(sizeSpec)
    when (tool) {
        DrawTool.Pen -> {
            if (points.size == 1) {
                drawCircle(color, sw / 2f, Offset(points[0].x * w, points[0].y * h))
                return
            }
            val path = (reusablePath ?: Path()).apply { rewind() }
            var prevX = points[0].x * w
            var prevY = points[0].y * h
            path.moveTo(prevX, prevY)
            for (i in 1 until points.size) {
                val curX = points[i].x * w
                val curY = points[i].y * h
                // Quadratic smoothing between midpoints for silky strokes.
                path.quadraticTo(prevX, prevY, (prevX + curX) * 0.5f, (prevY + curY) * 0.5f)
                prevX = curX
                prevY = curY
            }
            path.lineTo(prevX, prevY)
            val stroke = strokeCache?.get(sw) ?: Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(path, color, style = stroke)
        }
        DrawTool.Line -> {
            val first = points.first()
            val last = points.last()
            drawLine(color, Offset(first.x * w, first.y * h), Offset(last.x * w, last.y * h), sw, StrokeCap.Round)
        }
        DrawTool.Arrow -> {
            val first = points.first()
            val last = points.last()
            val a = Offset(first.x * w, first.y * h)
            val b = Offset(last.x * w, last.y * h)
            drawLine(color, a, b, sw, StrokeCap.Round)
            val angle = atan2(b.y - a.y, b.x - a.x)
            val head = sw * 4.2f
            val spread = 0.5f
            val p1 = Offset(b.x - head * cos(angle - spread), b.y - head * sin(angle - spread))
            val p2 = Offset(b.x - head * cos(angle + spread), b.y - head * sin(angle + spread))
            drawLine(color, b, p1, sw, StrokeCap.Round)
            drawLine(color, b, p2, sw, StrokeCap.Round)
        }
        DrawTool.Rect -> {
            val first = points.first()
            val last = points.last()
            val ax = first.x * w
            val ay = first.y * h
            val bx = last.x * w
            val by = last.y * h
            val tl = Offset(min(ax, bx), min(ay, by))
            val sz = Size(abs(bx - ax), abs(by - ay))
            val stroke = strokeCache?.get(sw) ?: Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawRoundRect(color, tl, sz, androidx.compose.ui.geometry.CornerRadius(sw * 1.2f), style = stroke)
        }
        DrawTool.Ellipse -> {
            val first = points.first()
            val last = points.last()
            val ax = first.x * w
            val ay = first.y * h
            val bx = last.x * w
            val by = last.y * h
            val tl = Offset(min(ax, bx), min(ay, by))
            val sz = Size(abs(bx - ax), abs(by - ay))
            val stroke = strokeCache?.get(sw) ?: Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawOval(color, topLeft = tl, size = sz, style = stroke)
        }
    }
}

private class StrokeCache {
    private var lastWidth = Float.NaN
    private var cached: Stroke? = null

    fun get(width: Float): Stroke {
        val c = cached
        if (c != null && lastWidth == width) return c
        return Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round).also {
            lastWidth = width
            cached = it
        }
    }
}

/** Read-only rendering of saved annotations. */
@Composable
fun AnnotationLayer(shapes: List<Shape>, modifier: Modifier = Modifier) {
    if (shapes.isEmpty()) return
    val path = remember { Path() }
    val strokes = remember { StrokeCache() }
    Canvas(modifier.fillMaxSize()) {
        for (i in shapes.indices) {
            val s = shapes[i]
            drawStrokePoints(s.tool, s.color, s.size, s.points, path, strokes)
        }
    }
}

/**
 * Interactive drawing surface. [shapes] is hoisted so the composer owns the drawing.
 * Single-finger drags draw; adding a second finger cancels any incipient stroke and lets
 * an ancestor [ZoomBox] handle 2-finger pinch-zoom and pan.
 */
@Composable
fun DrawingLayer(
    shapes: List<Shape>,
    tool: DrawTool,
    color: Color,
    onShapeAdded: (Shape) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activePoints = remember { mutableListOf<Offset>() }
    var activeTool by remember { mutableStateOf<DrawTool?>(null) }
    var activeColor by remember { mutableStateOf(Color.Unspecified) }
    var revision by remember { mutableIntStateOf(0) }
    val path = remember { Path() }
    val strokes = remember { StrokeCache() }
    Canvas(
        modifier
            .fillMaxSize()
            .pointerInput(tool, color) {
                fun norm(o: Offset) = Offset(
                    (o.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f),
                    (o.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f),
                )
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downId = down.id
                    val downPos = down.position
                    val touchSlop = viewConfiguration.touchSlop
                    val startNorm = norm(downPos)
                    var started = false
                    var multiTouch = down.isConsumed
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        val change = event.changes.firstOrNull { it.id == downId }
                        if (pressed.size >= 2 || change?.isConsumed == true) {
                            // 2+ fingers (including one on the letterbox consumed by ZoomBox on Initial pass):
                            // cancel any in-progress stroke and leave the gesture to ZoomBox.
                            if (started) {
                                activePoints.clear()
                                activeTool = null
                                revision++
                                started = false
                            }
                            multiTouch = true
                            continue
                        }
                        if (pressed.isEmpty()) break
                        if (multiTouch || change == null) continue
                        val p = norm(change.position)
                        if (!started) {
                            if ((change.position - downPos).getDistance() < touchSlop) continue
                            activePoints.clear()
                            activePoints.add(startNorm)
                            activePoints.add(p)
                            activeTool = tool
                            activeColor = color
                            started = true
                            change.consume()
                            revision++
                        } else {
                            change.consume()
                            if (tool == DrawTool.Pen) {
                                val last = activePoints.lastOrNull()
                                if (last != null) {
                                    val dx = (p.x - last.x) * size.width
                                    val dy = (p.y - last.y) * size.height
                                    if (dx * dx + dy * dy < MIN_POINT_DIST_SQ) continue
                                }
                                activePoints.add(p)
                            } else if (activePoints.size >= 2) {
                                activePoints[1] = p
                            }
                            revision++
                        }
                    }
                    if (!multiTouch && started && activePoints.isNotEmpty()) {
                        val t = activeTool
                        if (t != null) {
                            onShapeAdded(Shape(t, activeColor, 8f, activePoints.toList()))
                        }
                    }
                    activePoints.clear()
                    activeTool = null
                    revision++
                }
            },
    ) {
        // Observe revision so dragging redraws the canvas without recomposing DrawingLayer.
        val rev = revision
        if (rev >= 0) {
            for (i in shapes.indices) {
                val s = shapes[i]
                drawStrokePoints(s.tool, s.color, s.size, s.points, path, strokes)
            }
            val t = activeTool
            if (t != null && activePoints.isNotEmpty()) {
                drawStrokePoints(t, activeColor, 8f, activePoints, path, strokes)
            }
        }
    }
}

/** ~2 px minimum spacing in screen space to decimate dense freehand touch streams. */
private const val MIN_POINT_DIST_SQ = 4f
