package app.ft.aa

import app.ft.core.ProtoReader
import app.ft.projection.CarTouch
import app.ft.projection.TouchFrame
import app.ft.projection.TouchStream
import app.ft.projection.MirrorTouchSequence
import org.junit.Assert.*
import org.junit.Test

class PinchTest {
    @Test fun bothPointsUseTheSameFrozenViewportAndKeepIds() {
        val viewport = AaTouchGestureViewport()
        val events = mutableListOf<ProtoReader>()
        fun route(t: CarTouch) {
            val bounds = if (t.action == CarTouch.DOWN) AaViewport(10, 20, 200, 100) else null
            viewport.route(t, bounds, 400, 200) {
                events += ProtoReader(AaMessages.inputTouch(42L, it)).message(3)!!
            }
        }
        route(CarTouch(0, 60, 30))
        route(CarTouch(5, 60, 30, 110, 50, 1))
        route(CarTouch(2, 40, 20, 200, 90))
        route(CarTouch(6, 40, 20, 200, 90, 0))
        route(CarTouch(2, 201, 90))
        route(CarTouch(5, 201, 90, 30, 30, 1))
        route(CarTouch(1, 201, 90))
        route(CarTouch(2, 99, 99))
        assertEquals(listOf(0, 5, 2, 6, 2, 5, 6, 1), events.map { it.int(3) })
        assertEquals(listOf(0, 1, 0, 0, 0, 1, 1, 0), events.map { it.int(2) })
        val moved = events[2].messages(1)
        assertEquals(listOf(60, 380), moved.map { it.int(1) })
        assertEquals(listOf(0, 140), moved.map { it.int(2) })
        assertEquals(listOf(1), events[4].messages(1).map { it.int(3) })
        assertEquals(listOf(1, 0), events[5].messages(1).map { it.int(3) })
    }

    @Test fun missingCoordinatesDoNotCreateAFakeSecondPoint() {
        val stream = TouchStream()
        val frames = mutableListOf<TouchFrame>()
        fun send(t: CarTouch) = stream.accept(t) { frames += it }
        send(CarTouch(0, 10, 10))
        send(CarTouch(5, 10, 10))
        send(CarTouch(2, 15, 15))
        assertEquals(listOf(0, 2), frames.map { it.touch.action })
        send(CarTouch(2, 10, 10, 50, 60))
        assertEquals(5, frames.last().touch.action)
        send(CarTouch(3, 10, 10))
        send(CarTouch(2, 25, 30))
        assertEquals(3, frames.last().touch.action)
        assertEquals(50, frames.last().touch.x2)
    }

    @Test fun deferredPressBecomesPinchWithoutExtraTap() {
        val sequence = MirrorTouchSequence()
        sequence.accept(0, 30f, 20f, 100)
        assertEquals(0, sequence.beginPinch()?.action)
        assertNull(sequence.beginPinch())
        assertEquals(1, sequence.accept(1, 30f, 20f, 150).single().action)
    }
}
