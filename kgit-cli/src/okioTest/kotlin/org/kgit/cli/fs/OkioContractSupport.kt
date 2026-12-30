package org.kgit.cli.fs

import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.repo.RepositoryLocator
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Contract exercise for [OkioFileStore] against a real temporary directory.
 *
 * Platform tests inject their own [FileSystem] (`NodeJsFileSystem` for JS and
 * `FileSystem.SYSTEM` for Native) so this stays free of expect/actual.
 */
internal fun exerciseOkioFileStore(
    fileSystem: FileSystem,
    scratch: Path,
    symlinksSupported: Boolean,
    executableSupported: Boolean,
    posixPathsSupported: Boolean = symlinksSupported
) {
    val root = scratch / "store"
    val store = OkioFileStore(fileSystem, root.toString())

    // Basic write/read, listing, sizes and timestamps.
    store.write("dir/hello.txt", "hello\n".encodeToByteArray())
    assertTrue(store.exists("dir/hello.txt"))
    assertTrue(store.isFile("dir/hello.txt"))
    assertTrue(store.isRegularFile("dir/hello.txt"))
    assertFalse(store.isRegularFile("dir"))
    assertFalse(store.isDirectory("dir/hello.txt"))
    assertFalse(store.isSymbolicLink("dir/hello.txt"))
    assertEquals("hello\n", store.read("dir/hello.txt").decodeToString())
    assertEquals(6L, store.size("dir/hello.txt"))
    assertEquals(0L, store.size("dir"))
    assertEquals(listOf("hello.txt"), store.list("dir").map { it.name })
    assertTrue(store.lastModified("dir/hello.txt") >= 0L)

    // Ranged and bounded reads reject out-of-range requests.
    assertEquals("ell", store.readRange("dir/hello.txt", 1, 3).decodeToString())
    assertEquals(ByteArray(0).toList(), store.readRange("dir/hello.txt", 6, 0).toList())
    assertFailsWith<IllegalArgumentException> {
        store.readRange("dir/hello.txt", 5, 2)
    }
    assertEquals("hello\n", store.readLimited("dir/hello.txt", 6).decodeToString())
    assertFailsWith<FileTooLargeException> {
        store.readLimited("dir/hello.txt", 5)
    }
    assertFailsWith<NoSuchFileException> { store.read("missing.txt") }
    assertFailsWith<NoSuchFileException> { store.readRange("missing.txt", 0, 1) }

    // Exclusive create is the lock primitive.
    assertTrue(store.createNew("lock", "first".encodeToByteArray()))
    assertFalse(store.createNew("lock", "second".encodeToByteArray()))
    assertEquals("first", store.read("lock").decodeToString())

    // Move replaces an existing file and creates destination parents.
    store.write("moved/old.txt", "old".encodeToByteArray())
    store.move("moved/old.txt", "moved/new/deep.txt")
    assertFalse(store.exists("moved/old.txt"))
    assertEquals("old", store.read("moved/new/deep.txt").decodeToString())
    store.write("moved/replacement.txt", "replacement".encodeToByteArray())
    store.move("moved/replacement.txt", "moved/new/deep.txt")
    assertFalse(store.exists("moved/replacement.txt"))
    assertEquals("replacement", store.read("moved/new/deep.txt").decodeToString())

    // Failed moves must never destroy an existing destination directory or file.
    store.write("move-source.txt", "new-content".encodeToByteArray())
    store.mkdirs("move-dest-dir")
    store.write("move-dest-dir/keep.txt", "keep".encodeToByteArray())
    assertFailsWith<IOException> { store.move("move-source.txt", "move-dest-dir") }
    assertEquals("new-content", store.read("move-source.txt").decodeToString())
    assertEquals("keep", store.read("move-dest-dir/keep.txt").decodeToString())
    store.delete("move-source.txt")
    store.deleteRecursively("move-dest-dir")

    store.write("existing-target.txt", "keep-target".encodeToByteArray())
    assertFailsWith<NoSuchFileException> {
        store.move("missing-source.txt", "existing-target.txt")
    }
    assertEquals("keep-target", store.read("existing-target.txt").decodeToString())
    store.delete("existing-target.txt")

    // Directory operations, recursive delete and file delete.
    store.mkdirs("a/b/c")
    assertTrue(store.isDirectory("a/b/c"))
    store.write("a/b/c/file.txt", byteArrayOf(1, 2, 3))
    assertEquals(
        listOf("file.txt"),
        store.list("a/b/c").map { it.name }
    )
    store.delete("a/b/c/file.txt")
    assertFalse(store.exists("a/b/c/file.txt"))
    assertFailsWith<NoSuchFileException> { store.delete("a/b/c/file.txt") }
    store.deleteRecursively("a")
    assertFalse(store.exists("a"))
    store.deleteRecursively("a")

    // Path traversal is rejected before touching the filesystem.
    assertFailsWith<IllegalArgumentException> { store.write("../escape.txt", byteArrayOf(1)) }
    assertFailsWith<IllegalArgumentException> { store.read("/absolute.txt") }
    assertFailsWith<IllegalArgumentException> { store.exists("bad\u0000name") }

    if (executableSupported) {
        store.write("script.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
        assertTrue(store.isExecutable("script.sh"))
        store.setExecutable("script.sh", false)
        assertFalse(store.isExecutable("script.sh"))
        store.setExecutable("script.sh", true)
        assertTrue(store.isExecutable("script.sh"))
    }

    if (symlinksSupported) {
        store.write("target.txt", "target-content".encodeToByteArray())
        store.writeSymbolicLink("link.txt", "target.txt")
        assertTrue(store.isSymbolicLink("link.txt"))
        assertFalse(store.isDirectory("link.txt"))
        assertFalse(store.isFile("link.txt"))
        assertFalse(store.isRegularFile("link.txt"))
        assertEquals("target.txt", store.readSymbolicLink("link.txt"))
        assertEquals("target-content", store.read("link.txt").decodeToString())
        val listed = store.list("").associateBy { it.name }
        assertTrue(listed.getValue("link.txt").isSymbolicLink)
        assertFalse(listed.getValue("link.txt").isDirectory)

        // Okio's Path parser normalizes these targets; the raw platform path
        // must round-trip them byte-for-byte as Git stores them.
        val exactTargets = listOf("dir/", "./a", "a//b", "../d")
        for ((index, exact) in exactTargets.withIndex()) {
            val name = "exact-$index"
            store.writeSymbolicLink(name, exact)
            assertTrue(store.isSymbolicLink(name))
            assertEquals(exact, store.readSymbolicLink(name))
            assertEquals(exact.encodeToByteArray().toList(), store.readSymbolicLinkBytes(name).toList())
        }

        // Writes may not escape the root through a symlink.
        val outside = scratch / "outside"
        fileSystem.createDirectories(outside)
        store.writeSymbolicLink("escape", "../outside")
        assertFailsWith<okio.IOException> {
            store.write("escape/escaped.txt", "nope".encodeToByteArray())
        }
        assertFalse(fileSystem.exists(outside / "escaped.txt"))

        // A non-host or forwarding FileSystem must receive symlink operations
        // itself instead of the store bypassing it for host primitives.
        val forwardingRoot = scratch / "forwarding-store"
        val spy = SymlinkSpyFileSystem(fileSystem, "wrapped-target".toPath())
        val spyStore = OkioFileStore(spy, forwardingRoot.toString())
        spyStore.writeSymbolicLink("wrapped-link", "host-target")
        assertEquals(1, spy.createSymlinkCalls)
        assertEquals("host-target", spy.createdTarget)
        assertEquals("wrapped-target", spyStore.readSymbolicLink("wrapped-link"))
        assertNull(fileSystem.metadataOrNull(forwardingRoot / "wrapped-link"))
    }

    if (posixPathsSupported) {
        // A backslash is an ordinary name character on POSIX. It must never be
        // split into a directory separator by the Okio Path parser.
        store.deleteRecursively("dir")
        val backslashName = "dir\\file"
        val payload = "backslash\\name\n".encodeToByteArray()
        store.write(backslashName, payload)
        assertTrue(store.exists(backslashName))
        assertTrue(store.isFile(backslashName))
        assertTrue(store.isRegularFile(backslashName))
        assertFalse(store.isDirectory(backslashName))
        assertFalse(store.exists("dir/file"))
        assertFalse(store.exists("dir"))
        assertEquals(payload.decodeToString(), store.read(backslashName).decodeToString())
        assertEquals(payload.toList(), store.readRange(backslashName, 0, payload.size).toList())
        assertEquals(payload.toList(), store.readLimited(backslashName, payload.size.toLong()).toList())
        val rootNames = store.list("")
        assertEquals(listOf(backslashName), rootNames.filter { it.name.contains('\\') }.map { it.name })
        assertTrue(rootNames.none { it.name == "dir" })

        assertTrue(store.createNew("lock\\a", "x".encodeToByteArray()))
        assertFalse(store.createNew("lock\\a", "y".encodeToByteArray()))
        assertEquals("x", store.read("lock\\a").decodeToString())
        store.move("lock\\a", "moved\\b")
        assertFalse(store.exists("lock\\a"))
        assertEquals("x", store.read("moved\\b").decodeToString())
        store.delete(backslashName)
        assertFalse(store.exists(backslashName))
        store.delete("moved\\b")
        assertFalse(store.exists("moved\\b"))

        // A normal directory can contain a child whose whole name has a backslash.
        store.write("sub/dir\\file", payload)
        assertTrue(store.isDirectory("sub"))
        assertEquals(listOf("dir\\file"), store.list("sub").map { it.name })
        assertEquals(payload.toList(), store.read("sub/dir\\file").toList())
        store.deleteRecursively("sub")
        assertFalse(store.exists("sub"))

        if (symlinksSupported) {
            store.writeSymbolicLink("link\\x", "dir/")
            assertTrue(store.isSymbolicLink("link\\x"))
            assertEquals("dir/", store.readSymbolicLink("link\\x"))
            store.delete("link\\x")
        }
        if (executableSupported) {
            store.write("script\\x", "#!/bin/sh\n".encodeToByteArray(), executable = true)
            assertTrue(store.isExecutable("script\\x"))
            store.setExecutable("script\\x", false)
            assertFalse(store.isExecutable("script\\x"))
            store.delete("script\\x")
        }
    }

    if (symlinksSupported) {
        // A `.git` entry may be a symbolic link to the real Git directory.
        val realGit = scratch / "real-git-dir"
        fileSystem.createDirectories(realGit / "objects")
        fileSystem.write(realGit / "HEAD") { writeUtf8("ref: refs/heads/main\n") }
        val linkedGit = scratch / "linked-git-dir"
        fileSystem.createSymlink(linkedGit, "real-git-dir".toPath())
        val linkedStore = OkioFileStore(fileSystem, linkedGit.toString())
        assertTrue(linkedStore.isDirectory("objects"))
        assertEquals("ref: refs/heads/main\n", linkedStore.read("HEAD").decodeToString())
        linkedStore.write("config", "linked\n".encodeToByteArray())
        assertEquals(
            "linked\n",
            fileSystem.read(realGit / "config") { readUtf8() }
        )

        // Dangling links and links to regular files are still rejected.
        val dangling = scratch / "dangling-git-dir"
        fileSystem.createSymlink(dangling, "missing-git-dir".toPath())
        assertFailsWith<IllegalArgumentException> {
            OkioFileStore(fileSystem, dangling.toString())
        }
        assertTrue(fileSystem.metadataOrNull(dangling)?.symlinkTarget != null)

        val plain = scratch / "plain-file"
        fileSystem.write(plain) { writeUtf8("not a directory\n") }
        val fileLink = scratch / "file-git-dir"
        fileSystem.createSymlink(fileLink, "plain-file".toPath())
        assertFailsWith<IllegalArgumentException> {
            OkioFileStore(fileSystem, fileLink.toString())
        }
    }

    // Fault-injected moves: a vanished source must preserve the destination,
    // while a real same-parent destination conflict can still be replaced.
    val faultRoot = (scratch / "fault-store").toString()
    val disappearing = DisappearingSourceFileSystem(fileSystem)
    val disappearingStore = OkioFileStore(disappearing, faultRoot)
    disappearingStore.write("source.txt", "new".encodeToByteArray())
    disappearingStore.write("target.txt", "old".encodeToByteArray())
    disappearing.failNextMove = true
    assertFailsWith<IOException> { disappearingStore.move("source.txt", "target.txt") }
    assertFalse(disappearingStore.exists("source.txt"))
    assertEquals("old", disappearingStore.read("target.txt").decodeToString())
    disappearingStore.delete("target.txt")

    val conflict = ConflictOnceFileSystem(fileSystem)
    val conflictStore = OkioFileStore(conflict, faultRoot)
    conflictStore.write("source.txt", "new".encodeToByteArray())
    conflictStore.write("target.txt", "old".encodeToByteArray())
    assertTrue(conflict.failNextMove)
    conflictStore.move("source.txt", "target.txt")
    assertFalse(conflictStore.exists("source.txt"))
    assertEquals("new", conflictStore.read("target.txt").decodeToString())
    conflictStore.delete("target.txt")

    val nonConflict = NonConflictFailureFileSystem(fileSystem)
    val nonConflictStore = OkioFileStore(nonConflict, faultRoot)
    nonConflictStore.write("source.txt", "new".encodeToByteArray())
    nonConflictStore.write("target.txt", "old".encodeToByteArray())
    nonConflict.failNextMove = true
    assertFailsWith<IOException> { nonConflictStore.move("source.txt", "target.txt") }
    assertEquals("old", nonConflictStore.read("target.txt").decodeToString())
    assertTrue(nonConflictStore.exists("source.txt"))

    val crossParentConflict = ConflictOnceFileSystem(fileSystem)
    val crossParentStore = OkioFileStore(crossParentConflict, faultRoot)
    crossParentStore.write("nested/source.txt", "new".encodeToByteArray())
    crossParentStore.write("cross-target.txt", "old".encodeToByteArray())
    assertTrue(crossParentConflict.failNextMove)
    assertFailsWith<IOException> {
        crossParentStore.move("nested/source.txt", "cross-target.txt")
    }
    assertEquals("old", crossParentStore.read("cross-target.txt").decodeToString())
    assertTrue(crossParentStore.exists("nested/source.txt"))
}

private class DisappearingSourceFileSystem(delegate: FileSystem) : ForwardingFileSystem(delegate) {
    var failNextMove = false

    override fun atomicMove(source: Path, target: Path) {
        if (failNextMove) {
            failNextMove = false
            delete(source, mustExist = false)
            throw IOException("source disappeared during rename")
        }
        super.atomicMove(source, target)
    }
}

private class ConflictOnceFileSystem(delegate: FileSystem) : ForwardingFileSystem(delegate) {
    var failNextMove = true

    override fun atomicMove(source: Path, target: Path) {
        if (failNextMove && metadataOrNull(target) != null) {
            failNextMove = false
            throw IOException("EEXIST: target already exists")
        }
        super.atomicMove(source, target)
    }
}

private class NonConflictFailureFileSystem(delegate: FileSystem) : ForwardingFileSystem(delegate) {
    var failNextMove = false

    override fun atomicMove(source: Path, target: Path) {
        if (failNextMove) {
            failNextMove = false
            throw IOException("disk full")
        }
        super.atomicMove(source, target)
    }
}

private class SymlinkSpyFileSystem(
    delegate: FileSystem,
    private val spoofTarget: Path
) : ForwardingFileSystem(delegate) {
    var createSymlinkCalls = 0
    var createdTarget: String? = null
    private var created = false

    override fun createSymlink(source: Path, target: Path) {
        createSymlinkCalls++
        createdTarget = target.toString()
        created = true
    }

    override fun metadataOrNull(path: Path): okio.FileMetadata? {
        if (created && path.name == "wrapped-link") {
            return okio.FileMetadata(symlinkTarget = spoofTarget)
        }
        return super.metadataOrNull(path)
    }
}

/**
 * Discovery beyond the JVM: Okio paths must find `.git` directories, follow
 * `.git` file indirection and recognize bare repositories.
 */
internal fun exerciseOkioRepositoryLocator(
    fileSystem: FileSystem,
    scratch: Path,
    windows: Boolean
) {
    val work = scratch / "work"
    val nested = work / "sub"
    val dotGit = work / ".git"
    fileSystem.createDirectories(nested)
    fileSystem.createDirectories(dotGit / "objects")
    fileSystem.createDirectories(dotGit / "refs")
    fileSystem.write(dotGit / "HEAD") { writeUtf8("ref: refs/heads/main\n") }

    val location = RepositoryLocator.locate(
        OkioRepositoryPath(fileSystem, nested.toString(), windows)
    )
    assertEquals(HostPath.normalize(dotGit.toString(), windows), location.gitDir.value)
    assertEquals(HostPath.normalize(work.toString(), windows), location.workTree?.value)

    val separate = scratch / "separate.git"
    fileSystem.createDirectories(separate / "objects")
    fileSystem.createDirectories(separate / "refs")
    fileSystem.write(separate / "HEAD") { writeUtf8("ref: refs/heads/main\n") }

    val linked = scratch / "linked"
    fileSystem.createDirectories(linked)
    fileSystem.write(linked / ".git") { writeUtf8("gitdir: ../separate.git\n") }
    val linkedLocation = RepositoryLocator.locate(
        OkioRepositoryPath(fileSystem, linked.toString(), windows)
    )
    assertEquals(HostPath.normalize(separate.toString(), windows), linkedLocation.gitDir.value)
    assertEquals(HostPath.normalize(linked.toString(), windows), linkedLocation.workTree?.value)

    val bare = RepositoryLocator.locate(
        OkioRepositoryPath(fileSystem, separate.toString(), windows)
    )
    assertEquals(HostPath.normalize(separate.toString(), windows), bare.gitDir.value)
    assertNull(bare.workTree)
}

internal fun okioTestTempDirectory(fileSystem: FileSystem, prefix: String): Path {
    val base = FileSystem.SYSTEM_TEMPORARY_DIRECTORY
    repeat(32) {
        val candidate = base / "$prefix${Random.nextLong().toULong().toString(16)}"
        if (fileSystem.metadataOrNull(candidate) == null) {
            fileSystem.createDirectory(candidate, mustCreate = true)
            return candidate
        }
    }
    throw IllegalStateException("could not allocate a temporary test directory")
}
