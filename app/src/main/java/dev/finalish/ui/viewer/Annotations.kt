package dev.finalish.ui.viewer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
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
import kotlin.math.atan2
import kotlin.math.cos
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
                val minX = s.points.minOf { it.x }
                val minY = s.points.minOf { it.y }
                val maxX = s.points.maxOf { it.x }
                val maxY = s.points.maxOf { it.y }
                add(buildJsonObject {
                    put("tool", s.tool.wire)
                    put("color", hex(s.color))
                    put("size", s.size)
                    when (s.tool) {
                        DrawTool.Pen -> {
                            put("x", minX); put("y", minY); put("w", maxX - minX); put("h", maxY - minY)
                            put("ix", s.points.first().x); put("iy", s.points.first().y)
                            // Frame.io stores freehand strokes as parallel coordinate arrays.
                            put("xs", buildJsonArray { s.points.forEach { add(JsonPrimitive(it.x)) } })
                            put("ys", buildJsonArray { s.points.forEach { add(JsonPrimitive(it.y)) } })
                        }
                        DrawTool.Rect -> {
                            put("x", minX); put("y", minY); put("w", maxX - minX); put("h", maxY - minY)
                            put("ix", s.points[0].x); put("iy", s.points[0].y)
                            put("radius", 8)
                        }
                        DrawTool.Line -> {
                            // Lines use endpoint coordinates (validated by the V4 API).
                            put("x1", s.points.first().x); put("y1", s.points.first().y)
                            put("x2", s.points.last().x); put("y2", s.points.last().y)
                        }
                        DrawTool.Arrow -> {
                            val a = s.points.first()
                            val b = s.points.last()
                            put("x", a.x); put("y", a.y); put("w", b.x - a.x); put("h", b.y - a.y)
                            put("ix", a.x); put("iy", a.y)
                        }
                    }
                })
            }
        }
        return arr.toString()
    }

    private fun hex(c: Color) = String.format("#%06X", c.toArgb() and 0xFFFFFF)

    private fun parseColor(s: String?): Color = runCatching {
        Color((s ?: "#F22237").toColorInt())
    }.getOrDefault(Color(0xFFF22237))
}

/** Stroke width scales with the rendered frame so drawings look the same at any size. */
private fun DrawScope.strokeWidth(sizeSpec: Float) = (sizeSpec / 1000f * size.width).coerceIn(2f, 18f)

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
            val sz = Size(kotlin.math.abs(bx - ax), kotlin.math.abs(by - ay))
            val stroke = strokeCache?.get(sw) ?: Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawRoundRect(color, tl, sz, androidx.compose.ui.geometry.CornerRadius(sw * 1.2f), style = stroke)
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

/** Interactive drawing surface. [shapes] is hoisted so the composer owns the drawing. */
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
                    (o.x / size.width).coerceIn(0f, 1f),
                    (o.y / size.height).coerceIn(0f, 1f),
                )
                detectDragGestures(
                    onDragStart = { start ->
                        val p = norm(start)
                        activePoints.clear()
                        activePoints.add(p)
                        activePoints.add(p)
                        activeTool = tool
                        activeColor = color
                        revision++
                    },
                    onDragEnd = {
                        val t = activeTool
                        if (t != null && activePoints.isNotEmpty()) {
                            val finalPoints = if (t == DrawTool.Pen && activePoints.size > 1) {
                                activePoints.subList(1, activePoints.size).toList()
                            } else {
                                activePoints.toList()
                            }
                            onShapeAdded(Shape(t, activeColor, 8f, finalPoints))
                        }
                        activePoints.clear()
                        activeTool = null
                        revision++
                    },
                    onDragCancel = {
                        activePoints.clear()
                        activeTool = null
                        revision++
                    },
                ) { change, _ ->
                    change.consume()
                    val t = activeTool ?: return@detectDragGestures
                    val p = norm(change.position)
                    if (t == DrawTool.Pen) {
                        val last = activePoints.lastOrNull()
                        if (last != null) {
                            val dx = (p.x - last.x) * size.width
                            val dy = (p.y - last.y) * size.height
                            if (dx * dx + dy * dy < MIN_POINT_DIST_SQ) return@detectDragGestures
                        }
                        activePoints.add(p)
                    } else if (activePoints.size >= 2) {
                        activePoints[1] = p
                    }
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
