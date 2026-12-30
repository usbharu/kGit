package org.kgit.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.core.ObjectId

class LogGraphTest {
    private fun id(byte: Byte): ObjectId =
        ObjectId.fromRaw(ByteArray(ObjectId.RAW_BYTES) { byte })

    private fun render(id: ObjectId, parents: List<ObjectId>): List<String> {
        val graph = LogGraph()
        graph.update(id, parents)
        val lines = ArrayList<String>()
        lines.add(graph.commitLine())
        var steps = 0
        while (graph.hasPendingLines()) {
            lines.add(graph.nextLine())
            check(++steps <= 16) { "graph did not settle after $steps rows" }
        }
        return lines
    }

    @Test
    fun threeParentCommitRendersUsingTheFirstTwoParents() {
        val merge = id(0x0a)
        val firstParent = id(0x01)
        val secondParent = id(0x02)
        val thirdParent = id(0x03)

        val octopus = render(merge, listOf(firstParent, secondParent, thirdParent))
        val twoParent = render(merge, listOf(firstParent, secondParent))

        assertTrue(octopus.isNotEmpty())
        assertTrue(octopus.first().startsWith("* "))
        assertEquals(twoParent, octopus)
        assertTrue(octopus.all { it.isNotBlank() })
    }
}
