package dev.finalish.ui.viewer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import dev.finalish.core.network.AppJson
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wire format here is what Frame.io's V4 API validates (see the 422s it returns). */
class AnnotationCodecTest {

    private val red = Color(0xFFF22237)

    @Test fun emptyEncodesToNull() = assertNull(AnnotationCodec.encode(emptyList()))

    @Test fun penUsesParallelCoordinateArrays() {
        val pen = Shape(DrawTool.Pen, red, 6f, listOf(Offset(0.1f, 0.2f), Offset(0.3f, 0.4f), Offset(0.5f, 0.1f)))
        val o = AppJson.parseToJsonElement(AnnotationCodec.encode(listOf(pen))!!).jsonArray[0].jsonObject
        assertEquals("pen", o["tool"]!!.jsonPrimitive.content)
        assertEquals("#F22237", o["color"]!!.jsonPrimitive.content)
        assertEquals(3, o["xs"]!!.jsonArray.size)
        assertEquals(3, o["ys"]!!.jsonArray.size)
        assertEquals(0.1, o["x"]!!.jsonPrimitive.content.toDouble(), 1e-6) // bounding box
    }

    @Test fun lineUsesEndpoints() {
        val line = Shape(DrawTool.Line, red, 6f, listOf(Offset(0.1f, 0.1f), Offset(0.9f, 0.5f)))
        val o = AppJson.parseToJsonElement(AnnotationCodec.encode(listOf(line))!!).jsonArray[0].jsonObject
        assertTrue(listOf("x1", "y1", "x2", "y2").all { it in o })
        assertEquals(0.9, o["x2"]!!.jsonPrimitive.content.toDouble(), 1e-6)
    }

    @Test fun roundTripKeepsToolsAndGeometry() {
        val shapes = listOf(
            Shape(DrawTool.Pen, red, 6f, listOf(Offset(0.1f, 0.2f), Offset(0.3f, 0.4f))),
            Shape(DrawTool.Rect, red, 4f, listOf(Offset(0.2f, 0.2f), Offset(0.6f, 0.7f))),
            Shape(DrawTool.Line, red, 4f, listOf(Offset(0.1f, 0.1f), Offset(0.9f, 0.5f))),
            Shape(DrawTool.Arrow, red, 4f, listOf(Offset(0.3f, 0.3f), Offset(0.8f, 0.6f))),
        )
        val back = AnnotationCodec.decode(AnnotationCodec.encode(shapes))
        assertEquals(shapes.map { it.tool }, back.map { it.tool })
        back.zip(shapes).forEach { (b, s) ->
            assertEquals(s.points.first().x, b.points.first().x, 1e-4f)
            assertEquals(s.points.last().y, b.points.last().y, 1e-4f)
        }
    }

    @Test fun garbageDecodesToNothing() {
        assertEquals(emptyList<Shape>(), AnnotationCodec.decode("not json"))
        assertEquals(emptyList<Shape>(), AnnotationCodec.decode(null))
    }

    @Test fun decodesCircleAndEllipseAndEncodesEllipseAsV4CompatibleClosedPen() {
        val webCircle = """[{"tool":"circle","color":"#00FF00","size":6,"x":0.2,"y":0.3,"w":0.4,"h":0.4}]"""
        val decoded = AnnotationCodec.decode(webCircle)
        assertEquals(1, decoded.size)
        assertEquals(DrawTool.Ellipse, decoded[0].tool)
        assertEquals(0.2f, decoded[0].points[0].x, 1e-4f)
        assertEquals(0.6f, decoded[0].points[1].x, 1e-4f)

        val centerCircle = """[{"tool":"ellipse","color":"#FF0000","size":8,"cx":0.5,"cy":0.5,"rx":0.2,"ry":0.1}]"""
        val decodedCenter = AnnotationCodec.decode(centerCircle)
        assertEquals(1, decodedCenter.size)
        assertEquals(DrawTool.Ellipse, decodedCenter[0].tool)
        assertEquals(0.3f, decodedCenter[0].points[0].x, 1e-4f)
        assertEquals(0.6f, decodedCenter[0].points[1].y, 1e-4f)

        // Frame.io V4 only accepts pen/line/arrow/rect: ellipses encode as a closed sampled pen loop.
        val encoded = AnnotationCodec.encode(decoded)!!
        val wire = AppJson.parseToJsonElement(encoded).jsonArray[0].jsonObject
        assertEquals("pen", wire["tool"]!!.jsonPrimitive.content)
        val xs = wire["xs"]!!.jsonArray
        val ys = wire["ys"]!!.jsonArray
        assertEquals(33, xs.size)
        assertEquals(33, ys.size)
        // Closed loop: first point equals last point.
        assertEquals(xs.first().jsonPrimitive.content.toFloat(), xs.last().jsonPrimitive.content.toFloat(), 1e-4f)
        assertEquals(ys.first().jsonPrimitive.content.toFloat(), ys.last().jsonPrimitive.content.toFloat(), 1e-4f)
        // Bounding box matches the original ellipse (x=0.2..0.6, y=0.3..0.7).
        assertEquals(0.2, wire["x"]!!.jsonPrimitive.content.toDouble(), 1e-3)
        assertEquals(0.3, wire["y"]!!.jsonPrimitive.content.toDouble(), 1e-3)
        assertEquals(0.4, wire["w"]!!.jsonPrimitive.content.toDouble(), 1e-3)
        assertEquals(0.4, wire["h"]!!.jsonPrimitive.content.toDouble(), 1e-3)

        val back = AnnotationCodec.decode(encoded).single()
        assertEquals(DrawTool.Pen, back.tool)
        assertEquals(33, back.points.size)
    }

    @Test fun rdpSimplificationReducesDensePenStrokeWhilePreservingShape() {
        // 100 nearly-collinear points forming an L-shape corner (0.1,0.1) -> (0.5,0.1) -> (0.5,0.9).
        val dense = buildList {
            for (i in 0..50) add(Offset(0.1f + 0.4f * (i / 50f), 0.1f))
            for (i in 1..50) add(Offset(0.5f, 0.1f + 0.8f * (i / 50f)))
        }
        val simplified = simplifyRdp(dense)
        assertEquals(3, simplified.size)
        assertEquals(0.1f, simplified[0].x, 1e-5f)
        assertEquals(0.1f, simplified[0].y, 1e-5f)
        assertEquals(0.5f, simplified[1].x, 1e-5f)
        assertEquals(0.1f, simplified[1].y, 1e-5f)
        assertEquals(0.5f, simplified[2].x, 1e-5f)
        assertEquals(0.9f, simplified[2].y, 1e-5f)

        // Also verified through AnnotationCodec.encode().
        val encoded = AnnotationCodec.encode(listOf(Shape(DrawTool.Pen, red, 8f, dense)))!!
        val decoded = AnnotationCodec.decode(encoded).single()
        assertTrue("Expected >= 80% point reduction, got ${decoded.points.size}", decoded.points.size <= 10)
    }

    @Test fun commentVisibilityWindowAllowsHalfFrameTolerance() {
        // 24 fps -> 1 frame = 41.67 ms, half-frame = 20 ms.
        assertTrue(isCommentVisibleAt(positionMs = 999L, commentStartMs = 1000L, durationFrames = null, fps = 24.0))
        assertTrue(isCommentVisibleAt(positionMs = 980L, commentStartMs = 1000L, durationFrames = null, fps = 24.0))
        assertTrue(isCommentVisibleAt(positionMs = 1020L, commentStartMs = 1000L, durationFrames = null, fps = 24.0))
        org.junit.Assert.assertFalse(isCommentVisibleAt(positionMs = 950L, commentStartMs = 1000L, durationFrames = null, fps = 24.0))

        // Range comment: 24 frames at 24 fps = 1000 ms (1000..2000 ± 20 ms).
        assertTrue(isCommentVisibleAt(positionMs = 2015L, commentStartMs = 1000L, durationFrames = 24, fps = 24.0))
        org.junit.Assert.assertFalse(isCommentVisibleAt(positionMs = 2050L, commentStartMs = 1000L, durationFrames = 24, fps = 24.0))

        // 60 fps -> half-frame clamped to minimum 16 ms.
        assertTrue(isCommentVisibleAt(positionMs = 984L, commentStartMs = 1000L, durationFrames = null, fps = 60.0))
        org.junit.Assert.assertFalse(isCommentVisibleAt(positionMs = 980L, commentStartMs = 1000L, durationFrames = null, fps = 60.0))
    }
}
