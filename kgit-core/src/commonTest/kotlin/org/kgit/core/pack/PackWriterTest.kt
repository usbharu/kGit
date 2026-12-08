package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.repo.Reachability
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.Sha1
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@MutationTest
class PackWriterTest {
    @Test
    fun writesAPackThatTheStrictReaderCanReadBack() {
        val fixture = newFixture()
        val reachable = Reachability(fixture.repository).collectAll()
        assertTrue(reachable.size >= 4, "fixture should have commits, trees and blobs")

        val result = runUnderTest { PackWriter(fixture.objects, fixture.gitStore).write(reachable) }

        assertEquals(reachable.size, result.objectCount)
        assertEquals("objects/pack/pack-${result.packChecksum.name()}.pack", result.packPath)
        assertEquals("objects/pack/pack-${result.packChecksum.name()}.idx", result.indexPath)
        assertTrue(fixture.gitStore.isFile(result.packPath))
        assertTrue(fixture.gitStore.isFile(result.indexPath))
        assertEquals(result.packSize, fixture.gitStore.size(result.packPath))
        assertEquals(result.indexSize, fixture.gitStore.size(result.indexPath))

        val packBytes = fixture.gitStore.read(result.packPath)
        assertContentEquals(
            result.packChecksum.toByteArray(),
            packBytes.copyOfRange(packBytes.size - 20, packBytes.size)
        )
        assertContentEquals(
            result.packChecksum.toByteArray(),
            Sha1.digest(packBytes, 0, packBytes.size - 20)
        )

        val pack = runUnderTest { PackFile.open(fixture.gitStore, result.indexPath) }
        assertEquals(reachable.size, runUnderTest { pack.objectCount })
        for (id in reachable) {
            val source = fixture.objects.readRaw(id)
            val packed = runUnderTest { pack.readRaw(id) }
            assertEquals(source.type, packed.type)
            assertContentEquals(source.data, packed.data)
        }
        val infos = runUnderTest { pack.entryInfos() }
        assertEquals(reachable.size, infos.size)
        assertTrue(infos.all { it.deltaDepth == 0 })
        assertTrue(infos.all { it.compressedSize > 0 && it.offset >= 12 })
    }

    @Test
    fun writesAnEmptyPackThatGitAcceptsAsAValidEmptyPack() {
        val fixture = newFixture()
        val result = runUnderTest { PackWriter(fixture.objects, fixture.gitStore).write(emptyList()) }

        assertEquals(0, result.objectCount)
        assertEquals(32, result.packSize)
        assertEquals(1072, result.indexSize)
        // SHA-1("PACK" + version 2 + object count 0), the same empty pack Git's
        // pack-objects creates when fed no objects.
        assertEquals("029d08823bd8a8eab510ad6ac75c823cfd3ed31e", result.packChecksum.name())
        val pack = runUnderTest { PackFile.open(fixture.gitStore, result.indexPath) }
        assertEquals(0, runUnderTest { pack.objectCount })
        assertTrue(runUnderTest { pack.entryInfos().isEmpty() })
    }

    @Test
    fun isDeterministicAndDeduplicatesObjectIds() {
        val fixture = newFixture()
        val ids = Reachability(fixture.repository).collectAll().toList()
        val writer = PackWriter(fixture.objects, fixture.gitStore)

        val first = runUnderTest { writer.write(ids + ids.take(2)) }
        val second = runUnderTest { writer.write(ids.reversed()) }

        assertEquals(first.packChecksum, second.packChecksum)
        assertEquals(first.packPath, second.packPath)
        assertEquals(ids.size, second.objectCount)
    }

    @Test
    fun rejectsMissingObjectsOversizedPacksAndExcessCounts() {
        val fixture = newFixture()
        val missing = ObjectId(ByteArray(20) { 0x5A })
        assertFailsWith<NoSuchObjectException> {
            runUnderTest { PackWriter(fixture.objects, fixture.gitStore).write(listOf(missing)) }
        }

        val blob = fixture.objects.insert(org.kgit.core.ObjectType.BLOB, "payload\n".encodeToByteArray())
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                PackWriter(
                    fixture.objects,
                    fixture.gitStore,
                    maxPackSizeBytes = 40
                ).write(listOf(blob))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                PackWriter(
                    fixture.objects,
                    fixture.gitStore,
                    maxObjectCount = 0
                ).write(listOf(blob))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PackWriter(fixture.objects, fixture.gitStore).write(listOf(blob), 10) }
        }

        val corruptContent = "corrupt me\n".encodeToByteArray()
        val corruptId = GitObjectCodec.hashObject(ObjectType.BLOB, corruptContent)
        val name = corruptId.name()
        fixture.gitStore.write(
            "objects/${name.substring(0, 2)}/${name.substring(2)}",
            byteArrayOf(0x78, 0x9C.toByte(), 0x00, 0x01)
        )
        assertFailsWith<CorruptObjectException> {
            runUnderTest { PackWriter(fixture.objects, fixture.gitStore).write(listOf(corruptId)) }
        }
    }

    private fun newFixture(): WorktreeFixture {
        val fixture = WorktreeFixture()
        val firstTree = fixture.tree(
            listOf(
                TestFile.text("hello.txt", "hello\n"),
                TestFile.text("dir/nested.txt", "nested\n")
            )
        )
        val first = fixture.commit(firstTree, message = "initial")
        fixture.setMain(first)
        val secondTree = fixture.tree(
            listOf(
                TestFile.text("hello.txt", "hello again\n"),
                TestFile.text("dir/nested.txt", "nested\n")
            )
        )
        val second = fixture.commit(secondTree, listOf(first), message = "second")
        fixture.setMain(second)
        fixture.repository.refDatabase.update(
            "refs/heads/side",
            first,
            ObjectId.ZERO
        )
        fixture.repository.refDatabase.update(
            "refs/tags/v1",
            first,
            ObjectId.ZERO
        )
        fixture.setIndex(secondTree)
        return fixture
    }
}
