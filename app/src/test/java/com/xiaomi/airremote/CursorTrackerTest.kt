package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorTrackerTest {
    @Test fun tracksSentMovementAsScreenFraction() {
        val tracker = CursorTracker(1920, 1080)
        tracker.onCalibratedCenter()
        tracker.onMovementSent(192, -108)
        assertEquals(0.6f, tracker.xFraction, 0.001f)
        assertEquals(0.4f, tracker.yFraction, 0.001f)
        assertEquals("600,400", tracker.tapText())
    }

    @Test fun edgeOvershootSnapsAndResyncs() {
        val tracker = CursorTracker(1920, 1080)
        tracker.onMovementSent(100_000, -100_000)
        assertEquals(1f, tracker.xFraction, 0f)
        assertEquals(0f, tracker.yFraction, 0f)
        assertTrue(tracker.synced)
        // Moving back from the edge starts from the exact edge.
        tracker.onMovementSent(-192, 108)
        assertEquals(0.9f, tracker.xFraction, 0.001f)
        assertEquals(0.1f, tracker.yFraction, 0.001f)
    }

    @Test fun calibrationRecenters() {
        val tracker = CursorTracker(1920, 1080)
        tracker.onMovementSent(500, 300)
        tracker.onCalibratedCenter()
        assertEquals(0.5f, tracker.xFraction, 0f)
        assertEquals(0.5f, tracker.yFraction, 0f)
        assertTrue(tracker.synced)
    }

    @Test fun realScreenSizeChangesStepFraction() {
        val tracker = CursorTracker(1920, 1080)
        tracker.onScreenSize(3840, 2160)
        tracker.onCalibratedCenter()
        tracker.onMovementSent(384, 216)
        assertEquals(0.6f, tracker.xFraction, 0.001f)
        assertEquals(0.6f, tracker.yFraction, 0.001f)
    }
}
