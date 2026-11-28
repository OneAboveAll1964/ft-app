package app.ft.projection

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.os.Handler
import android.view.Display
import android.view.Surface
import app.ft.FTApp
import app.ft.core.Prefs
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class CarDisplayTest {
    @Test fun stopRacingWithShowCannotLoseThePresentationOwner() {
        var car: CarDisplay? = null
        val attempted = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        var stopper: Thread? = null
        fixture(onShow = {
            stopper = Thread {
                attempted.countDown()
                car!!.stop()
                stopped.countDown()
            }.apply { start() }
            assertTrue(attempted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("stop must wait until show publishes its owner", stopped.await(100, java.util.concurrent.TimeUnit.MILLISECONDS))
        }) { f ->
            car = f.car
            f.start()
            // Execute show only; the stopper will enqueue cleanup after show releases the monitor.
            f.queue.removeFirst().run()
            assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
            stopper!!.join(5000)
            f.runMain()
            assertNull("show must complete without a swallowed assertion", f.failure)
            verify(f.presentations().single()).destroy()
            verify(f.vd).release()
            assertFalse(f.car.active.value)
        }
    }

    @Test fun stopBeforeQueuedShowNeverCreatesPresentationAndReleasesDisplayOnMain() = fixture { f ->
        f.start()
        f.car.stop()
        verify(f.vd, never()).release()
        f.runMain()
        assertTrue(f.presentations().isEmpty())
        verify(f.vd).release()
        assertFalse(f.car.active.value)
    }

    @Test fun shownPresentationIsDestroyedBeforeItsDisplayIsReleased() = fixture { f ->
        f.start()
        f.runMain()
        val p = f.presentations().single()
        assertTrue(f.car.active.value)
        f.car.stop()
        verify(p, never()).destroy()
        verify(f.vd, never()).release()
        f.runMain()
        inOrder(p, f.vd).apply {
            verify(p).show()
            verify(p).destroy()
            verify(f.vd).release()
        }
        assertFalse(f.car.active.value)
    }

    @Test fun failedShowDestroysUnpublishedPresentationAndReleasesDisplay() = fixture(failShow = true) { f ->
        f.start()
        f.runMain()
        val p = f.presentations().single()
        inOrder(p, f.vd).apply {
            verify(p).show()
            verify(p).destroy()
            verify(f.vd).release()
        }
        assertNotNull(f.failure)
        assertFalse(f.car.active.value)
        f.car.stop()
        f.runMain()
        verify(p, times(1)).destroy()
        verify(f.vd, times(1)).release()
    }

    @Test fun aaCapAppliesAtStartupAndRestoresLatestCarRate() = fixture { f ->
        f.car.setFrameRateCap(30)
        f.start(60)
        assertEquals(30, f.encoderRates.single())
        verify(f.gates().single()).start(30)
        assertEquals(30, f.video?.fps)
        f.car.setFrameRate(50)
        assertEquals(30, f.video?.fps)
        f.car.setFrameRateCap(0)
        assertEquals(50, f.video?.fps)
        verify(f.gates().single()).setRate(50)
    }

    @Test fun aaCapCannotRaiseThermallyLimitedRateAndSurvivesEncoderRestart() = fixture { f ->
        f.car.setFrameRateCap(30)
        f.start(60)
        f.car.setFrameRate(24)
        assertEquals(24, f.video?.fps)
        f.car.setFrameRateCap(0)
        assertEquals(24, f.video?.fps)
        f.car.setFrameRateCap(30)
        f.encoderFailures.last().invoke(mock(MediaCodec.CodecException::class.java))
        f.runMain()
        assertEquals(listOf(30, 24), f.encoderRates)
        assertEquals(24, f.video?.fps)
        f.car.setFrameRateCap(0)
        assertEquals(24, f.video?.fps)
        f.car.setFrameRate(60)
        assertEquals(60, f.video?.fps)
    }

    @Test fun alignedStreamKeepsContentAndTouchGeometryAcrossEncoderRetry() = fixture(alignedHeight = 912) { f ->
        f.car.start(VideoPlan(1920, 904, 1920, 904, 30, 8_000_000), {}, { _, _ -> },
            alignedStreamLimit = 1920 to 1080, content = {})
        assertEquals(904, f.car.height)
        assertEquals(912, f.video?.streamHeight)
        assertEquals(true, f.video?.preserveAspect)
        assertEquals(960 to 0, f.car.toContent(960, 4))
        assertEquals(960 to 452, f.car.toContent(960, 456))
        f.encoderFailures.last().invoke(mock(MediaCodec.CodecException::class.java))
        f.runMain()
        assertEquals(listOf(904, 912), f.encoderHeights)
        assertEquals(912, f.video?.streamHeight)
        assertEquals(960 to 452, f.car.toContent(960, 456))
    }

    @Test fun encoderFailureAfterOutputRetriesSameCandidateBeforeAdvancing() = fixture(producedOutput = true) { f ->
        f.start()
        f.encoderFailures.last().invoke(mock(MediaCodec.CodecException::class.java))
        f.runMain()
        f.encoderFailures.last().invoke(mock(MediaCodec.CodecException::class.java))
        f.runMain()
        assertEquals(listOf(0, 0, 1), f.encoderCandidates)
    }

    @Test fun fallbackDuringRestartGetsItsOwnRetryEvenIfItIsTheLastCandidate() =
        fixture(producedOutput = true, selectedCandidates = listOf(0, 1, 1)) { f ->
            f.start()
            repeat(2) {
                f.encoderFailures.last().invoke(mock(MediaCodec.CodecException::class.java))
                f.runMain()
            }
            assertEquals(listOf(0, 0, 1), f.encoderCandidates)
            assertNull(f.failure)
            val exhausted = mock(MediaCodec.CodecException::class.java)
            `when`(exhausted.stackTrace).thenReturn(emptyArray())
            f.encoderFailures.last().invoke(exhausted)
            f.runMain()
            assertSame(exhausted, f.failure)
        }

    private class Fixture(val car: CarDisplay, val vd: VirtualDisplay,
                          val queue: ArrayDeque<Runnable>, val encoderRates: List<Int>,
                          val encoderHeights: List<Int>,
                          val encoderCandidates: List<Int>,
                          val encoderFailures: List<(Throwable) -> Unit>,
                          val gates: () -> List<FrameGate>, val presentations: () -> List<CarPresentation>) {
        var failure: Throwable? = null
        var video: VideoPlan? = null
        init { car.onVideoChanged = { video = it } }
        fun start(fps: Int = 30) = car.start(VideoPlan(800, 480, 800, 480, fps, 3_000_000), {}, { _, _ -> },
            onFailure = { failure = it }, content = {})
        fun runMain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    }

    private fun fixture(
        failShow: Boolean = false,
        onShow: (() -> Unit)? = null,
        alignedHeight: Int? = null,
        producedOutput: Boolean = false,
        selectedCandidates: List<Int> = emptyList(),
        test: (Fixture) -> Unit
    ) {
        val appField = FTApp::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previousApp = appField.get(null)
        val app = mock(FTApp::class.java)
        `when`(app.prefs).thenReturn(mock(Prefs::class.java))
        appField.set(null, app)
        val context = mock(Context::class.java)
        val manager = mock(DisplayManager::class.java)
        val vd = mock(VirtualDisplay::class.java)
        val surface = mock(Surface::class.java)
        `when`(vd.display).thenReturn(mock(Display::class.java))
        `when`(context.getSystemService(Context.DISPLAY_SERVICE)).thenReturn(manager)
        `when`(manager.createVirtualDisplay(anyString(), anyInt(), anyInt(), anyInt(), any(Surface::class.java), anyInt())).thenReturn(vd)
        val queue = ArrayDeque<Runnable>()
        val encoderRates = ArrayList<Int>()
        val encoderHeights = ArrayList<Int>()
        val encoderCandidates = ArrayList<Int>()
        val encoderFailures = ArrayList<(Throwable) -> Unit>()
        try {
            mockConstruction(Handler::class.java) { handler, _ ->
                `when`(handler.post(any(Runnable::class.java))).thenAnswer {
                    queue.addLast(it.getArgument(0)); true
                }
            }.use {
                mockConstruction(DrawWatch::class.java).use {
                    mockConstruction(SurfaceEncoder::class.java) { encoder, construction ->
                        val requestedHeight = construction.arguments()[1] as Int
                        encoderHeights.add(requestedHeight)
                        encoderRates.add(construction.arguments()[2] as Int)
                        encoderCandidates.add(construction.arguments()[12] as Int)
                        `when`(encoder.width).thenReturn(construction.arguments()[0] as Int)
                        `when`(encoder.height).thenReturn(alignedHeight ?: requestedHeight)
                        @Suppress("UNCHECKED_CAST")
                        val failure = construction.arguments()[11] as (Throwable) -> Unit
                        encoderFailures.add(failure)
                        `when`(encoder.selectedCandidateIndex).thenReturn(
                            selectedCandidates.getOrNull(encoderCandidates.lastIndex) ?: encoderCandidates.last()
                        )
                        `when`(encoder.candidateCount).thenReturn(2)
                        `when`(encoder.hasProducedOutput).thenReturn(producedOutput)
                        `when`(encoder.surface).thenReturn(surface)
                    }.use {
                        mockConstruction(FrameGate::class.java) { gate, _ ->
                            `when`(gate.start(anyInt())).thenReturn(true)
                            `when`(gate.input).thenReturn(surface)
                        }.use { gates ->
                            mockConstruction(CarPresentation::class.java) { p, _ ->
                                if (failShow) doThrow(IllegalStateException("display vanished")).`when`(p).show()
                                else if (onShow != null) doAnswer { onShow(); null }.`when`(p).show()
                            }.use { presentations ->
                                val f = Fixture(CarDisplay(context), vd, queue, encoderRates, encoderHeights, encoderCandidates, encoderFailures,
                                    { gates.constructed() }, { presentations.constructed() })
                                try { test(f) } finally { f.car.stop(); f.runMain() }
                            }
                        }
                    }
                }
            }
        } finally { appField.set(null, previousApp) }
    }
}
