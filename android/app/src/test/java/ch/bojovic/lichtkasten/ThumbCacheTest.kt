package ch.bojovic.lichtkasten

import ch.bojovic.lichtkasten.media.StoreResult
import ch.bojovic.lichtkasten.media.ThumbMembership
import ch.bojovic.lichtkasten.media.isKeptThumb
import ch.bojovic.lichtkasten.media.sweepThumbDir
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbCacheTest {
    @Test
    fun keptNameIsPrefixEdgeJpg() {
        val keep = setOf("abc")
        assertTrue(isKeptThumb("abc-1024.jpg", keep))
        assertTrue(isKeptThumb("abc-4096.jpg", keep))
        assertFalse(isKeptThumb("abc-1024.jpg.part", keep))
        assertFalse(isKeptThumb("other-1024.jpg", keep))
        assertFalse(isKeptThumb("abc-.jpg", keep))
        assertFalse(isKeptThumb("abc-12x.jpg", keep))
        assertFalse(isKeptThumb("abc.jpg", keep))
        assertFalse(isKeptThumb("abc-1024.jpg", emptySet()))
    }

    @Test
    fun sweepDropsEverythingExceptTheListing() {
        val dir = tempDir()
        File(dir, "keep-1024.jpg").writeBytes(byteArrayOf(1))
        File(dir, "keep-4096.jpg").writeBytes(byteArrayOf(1))
        File(dir, "gone-1024.jpg").writeBytes(byteArrayOf(1))
        File(dir, "keep-1024.jpg.part").writeBytes(byteArrayOf(1))
        File(dir, "notes.txt").writeBytes(byteArrayOf(1))
        val removed = sweepThumbDir(dir, setOf("keep"))
        assertEquals(3, removed)
        assertEquals(setOf("keep-1024.jpg", "keep-4096.jpg"), dir.list()?.toSet())
    }

    @Test
    fun emptyListingDropsTheDirectory() {
        val dir = tempDir()
        File(dir, "a-1.jpg").writeBytes(byteArrayOf(1))
        assertEquals(1, sweepThumbDir(dir, emptySet()))
        assertEquals(0, dir.list()?.size)
    }

    @Test
    fun olderListingDoesNotDelete() {
        val dir = tempDir()
        val gate = ThumbMembership()
        File(dir, "one-1024.jpg").writeBytes(byteArrayOf(1))
        File(dir, "two-1024.jpg").writeBytes(byteArrayOf(1))
        val older = gate.begin()
        val newer = gate.begin()
        assertEquals(0, gate.retain(older, setOf("one"), dir) { true })
        assertEquals(setOf("one-1024.jpg", "two-1024.jpg"), dir.list()?.toSet())
        assertEquals(1, gate.retain(newer, setOf("one"), dir) { true })
        assertEquals(setOf("one-1024.jpg"), dir.list()?.toSet())
        assertTrue(gate.allows("one"))
        assertFalse(gate.allows("two"))
    }

    @Test
    fun revokedAccessLeavesTheListingUntouched() {
        val dir = tempDir()
        val gate = ThumbMembership()
        File(dir, "one-1024.jpg").writeBytes(byteArrayOf(1))
        val gen = gate.begin()
        assertEquals(0, gate.retain(gen, emptySet(), dir) { false })
        assertTrue(File(dir, "one-1024.jpg").isFile)
        assertTrue(gate.allows("one"))
    }

    @Test
    fun wipeRefusesLaterStores() {
        val dir = tempDir()
        val gate = ThumbMembership()
        File(dir, "one-1024.jpg").writeBytes(byteArrayOf(1))
        assertEquals(1, gate.wipe(dir))
        assertFalse(gate.allows("one"))
        val tmp = File(dir, "one-1024.jpg.part")
        tmp.writeBytes(byteArrayOf(2))
        assertEquals(StoreResult.Rejected, gate.commit("one", tmp, File(dir, "one-1024.jpg")))
        assertFalse(tmp.exists())
        assertFalse(File(dir, "one-1024.jpg").exists())
    }

    @Test
    fun deleteBlocksARewriteUntilTheNextListing() {
        val dir = tempDir()
        val gate = ThumbMembership()
        File(dir, "one-1024.jpg").writeBytes(byteArrayOf(1))
        gate.block(setOf("one"), dir)
        assertFalse(File(dir, "one-1024.jpg").exists())
        assertFalse(gate.allows("one"))
        val gen = gate.begin()
        gate.retain(gen, setOf("two"), dir) { true }
        assertTrue(gate.allows("two"))
        assertFalse(gate.allows("one"))
    }

    @Test
    fun applyLoadOnlyWhileItIsCurrentAndAllowed() {
        assertTrue(shouldApplyLoad(3, 3, MediaAccess.Full))
        assertTrue(shouldApplyLoad(3, 3, MediaAccess.Partial))
        assertFalse(shouldApplyLoad(3, 4, MediaAccess.Full))
        assertFalse(shouldApplyLoad(3, 3, MediaAccess.Denied))
        assertFalse(shouldApplyLoad(3, 3, MediaAccess.Unknown))
    }

    private fun tempDir(): File = File(System.getProperty("java.io.tmpdir"), "thumbs-" + System.nanoTime()).apply { mkdirs() }
}
