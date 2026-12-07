package ru.draughts.analyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PositionTrackerTest {
    @Test
    fun acceptsStableFramesAndFollowsBothTurns() {
        val tracker = PositionTracker()
        val initial = Draughts.initial()
        assertNull(tracker.offer(initial))
        assertEquals(Draughts.WHITE, tracker.offer(initial)?.turn)
        val next = Draughts.apply(initial, Draughts.legalMoves(initial, Draughts.WHITE).first())
        assertNull(tracker.offer(next))
        assertEquals(Draughts.BLACK, tracker.offer(next)?.turn)
        val reply = Draughts.apply(next, Draughts.legalMoves(next, Draughts.BLACK).first())
        assertNull(tracker.offer(reply))
        assertEquals(Draughts.WHITE, tracker.offer(reply)?.turn)
    }

    @Test
    fun rejectsSingleFrameNoiseAndWaitsForConfirmationAfterInterruption() {
        val tracker = PositionTracker()
        val initial = Draughts.initial()
        val next = Draughts.apply(initial, Draughts.legalMoves(initial, Draughts.WHITE).first())
        tracker.offer(initial)
        tracker.offer(initial)
        assertNull(tracker.offer(next))
        assertNull(tracker.offer(initial))
        assertNull(tracker.offer(next))
        tracker.interrupt()
        assertNull(tracker.offer(next))
        assertNotNull(tracker.offer(next))
    }

    @Test
    fun infersTurnFromFirstLegalTransitionInMidgame() {
        val tracker = PositionTracker()
        val initial = Draughts.initial()
        val midgame = Draughts.apply(initial, Draughts.legalMoves(initial, Draughts.WHITE).first())
        val next = Draughts.apply(midgame, Draughts.legalMoves(midgame, Draughts.BLACK).first())
        tracker.offer(midgame)
        assertNull(tracker.offer(midgame)?.turn)
        tracker.offer(next)
        assertEquals(Draughts.WHITE, tracker.offer(next)?.turn)
    }
}
