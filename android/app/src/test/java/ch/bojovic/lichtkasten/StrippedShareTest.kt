package ch.bojovic.lichtkasten

import ch.bojovic.lichtkasten.media.MediaKinds
import ch.bojovic.lichtkasten.media.OrientationAction
import ch.bojovic.lichtkasten.media.isFullFrame
import ch.bojovic.lichtkasten.media.orientationAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrippedShareTest {
    @Test
    fun fullFrameIsTheWholeStoredImage() {
        assertTrue(isFullFrame(0, 0, 4000, 3000, 4000, 3000))
        assertFalse(isFullFrame(0, 0, 3992, 3000, 4000, 3000))
        assertFalse(isFullFrame(8, 0, 3992, 3000, 4000, 3000))
        assertFalse(isFullFrame(0, 0, 0, 0, 0, 0))
    }

    @Test
    fun uprightNeedsNoTagAndUnknownIsRefused() {
        assertEquals(OrientationAction.None, orientationAction(0))
        assertEquals(OrientationAction.None, orientationAction(1))
        assertEquals(OrientationAction.Write(6), orientationAction(6))
        assertEquals(OrientationAction.Write(2), orientationAction(2))
        assertEquals(OrientationAction.Refuse, orientationAction(9))
    }

    @Test
    fun jpegDetectionIgnoresOtherStills() {
        assertTrue(MediaKinds.isJpeg("image/jpeg", "a.JPG"))
        assertTrue(MediaKinds.isJpeg("application/octet-stream", "a.jpeg"))
        assertFalse(MediaKinds.isJpeg("image/heic", "a.heic"))
        assertFalse(MediaKinds.isJpeg("image/png", "a.png"))
        assertFalse(MediaKinds.isJpeg("video/mp4", "a.mp4"))
    }
}
