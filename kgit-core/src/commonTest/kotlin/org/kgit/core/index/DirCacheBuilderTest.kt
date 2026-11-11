package org.kgit.core.index

import org.kgit.core.ObjectId
import org.kgit.core.objects.FileMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirCacheBuilderTest {
    private fun entry(path: String, stage: Int = 0, value: Int = 1): DirCacheEntry =
        DirCacheEntry(
            path = path,
            objectId = ObjectId(ByteArray(20) { value.toByte() }),
            mode = FileMode.REGULAR_FILE,
            stage = stage
        )

    @Test
    fun stageZeroReplacesEveryStageForThePath() {
        val builder = DirCacheBuilder()
        builder.addAll(
            listOf(
                entry("a", stage = 1, value = 1),
                entry("a", stage = 2, value = 2),
                entry("b", stage = 1, value = 3)
            )
        )
        builder.add(entry("a", stage = 0, value = 4))

        val cache = builder.build()
        assertEquals(listOf(0), cache.getEntries("a").map { it.stage })
        assertEquals(4, cache.getEntry("a")!!.objectId.toByteArray()[0].toInt())
        assertEquals(listOf(1), cache.getEntries("b").map { it.stage })
    }

    @Test
    fun nonzeroStagesOnlyReplaceTheirOwnStage() {
        val builder = DirCacheBuilder(version = 3)
        builder.add(entry("a", stage = 1, value = 1))
        builder.add(entry("a", stage = 2, value = 2))
        builder.add(entry("a", stage = 2, value = 9))

        val cache = builder.build()
        assertEquals(listOf(1, 2), cache.getEntries("a").map { it.stage })
        assertEquals(9, cache.getEntry("a", 2)!!.objectId.toByteArray()[0].toInt())
        assertEquals(3, cache.version)
    }

    @Test
    fun removeSupportsAllStagesOrOneStage() {
        val builder = DirCacheBuilder()
        builder.addAll(
            listOf(
                entry("a", stage = 0),
                entry("a", stage = 1),
                entry("b", stage = 1)
            )
        )
        builder.remove("a", stage = 1)
        assertEquals(listOf(0), builder.build().getEntries("a").map { it.stage })

        builder.remove("a")
        assertNull(builder.build().getEntry("a", 0))
        assertTrue(builder.build().getEntries("a").isEmpty())
        assertEquals(1, builder.build().size)
    }

    @Test
    fun clearKeepsConfigurationAndExtensions() {
        val extension = IndexExtension("REUC", byteArrayOf(1))
        val builder = DirCacheBuilder(version = 3, extensions = listOf(extension))
        builder.add(entry("a"))
        builder.clear()

        val cache = builder.build()
        assertTrue(cache.entries.isEmpty())
        assertEquals(3, cache.version)
        assertEquals(listOf(extension), cache.extensions)
    }
}
