package org.kgit.cli.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** String path rules shared by the JS and Native hosts. */
class HostPathTest {
    @Test
    fun normalizesPosixAndWindowsPaths() {
        assertEquals("/a/c", HostPath.normalize("/a/./b/../c", windows = false))
        assertEquals("/", HostPath.normalize("/..", windows = false))
        assertEquals("C:/repo", HostPath.normalize("C:\\work\\..\\repo", windows = true))
        assertEquals("C:/", HostPath.normalize("C:\\", windows = true))
        assertEquals("//server/share", HostPath.normalize("//server/share", windows = true))
    }

    @Test
    fun resolvesRelativeAndDrivePaths() {
        assertEquals("/work/repo/a", HostPath.resolve("/work/repo", "a", false))
        assertEquals("/work/repo", HostPath.resolve("/work/repo", ".", false))
        assertEquals("C:/repo/sub", HostPath.resolve("C:/repo", "sub", true))
        assertEquals("C:/other", HostPath.resolve("C:/repo", "C:/other", true))
        assertEquals("C:/", HostPath.resolve("C:/repo", "C:\\", true))
    }

    @Test
    fun backslashIsOnlyASeparatorOnWindows() {
        assertEquals("back\\slash.txt", HostPath.normalize("back\\slash.txt", windows = false))
        assertEquals("back/slash.txt", HostPath.normalize("back\\slash.txt", windows = true))
        assertFalse(HostPath.isAbsolute("\\tmp", windows = false))
        assertTrue(HostPath.isAbsolute("\\tmp", windows = true))
    }

    @Test
    fun resolvingASiblingOfTheRootDoesNotCreateADoubleSlash() {
        assertEquals("/x", HostPath.resolveSibling("/", "x", windows = false))
        assertEquals("C:/x", HostPath.resolveSibling("C:/", "x", windows = true))
    }

    @Test
    fun parentAndFileNameHandleRoots() {
        assertEquals("/work", HostPath.parent("/work/repo", false))
        assertEquals("/", HostPath.parent("/work", false))
        assertEquals(null, HostPath.parent("/", false))
        assertEquals("C:/", HostPath.parent("C:/repo", true))
        assertEquals(null, HostPath.parent("C:/", true))
        assertEquals("repo", HostPath.fileName("/work/repo", false))
        assertEquals(null, HostPath.fileName("/", false))
    }

    @Test
    fun detectsAbsolutePathsAndDriveLetters() {
        assertTrue(HostPath.isAbsolute("/tmp", false))
        assertTrue(HostPath.isAbsolute("C:/tmp", true))
        assertTrue(HostPath.isAbsolute("C:\\tmp", true))
        assertFalse(HostPath.isAbsolute("tmp", true))
        assertFalse(HostPath.isAbsolute("C:tmp", true))
        assertTrue(HostPath.hasDrivePrefix("C:/tmp"))
    }

    @Test
    fun prefixAndRelativePathsAreComponentAware() {
        assertTrue(HostPath.pathStartsWith("/a/b/c", "/a/b", false))
        assertTrue(HostPath.pathStartsWith("/a/b", "/a/b", false))
        assertFalse(HostPath.pathStartsWith("/a/bc", "/a/b", false))
        assertTrue(HostPath.pathStartsWith("C:/A/B", "c:/a", true))
        assertEquals("c", HostPath.relativePath("/a/b", "/a/b/c", false))
        assertEquals("../d", HostPath.relativePath("/a/b/c", "/a/b/d", false))
        assertEquals("", HostPath.relativePath("/a/b", "/a/b", false))
    }

    @Test
    fun driveRelativePathsAreNotTreatedAsDriveRoots() {
        assertFalse(HostPath.isAbsolute("C:foo", true))
        assertEquals("C:foo", HostPath.normalize("C:foo", true))
        assertEquals("C:/repo/foo", HostPath.resolve("C:/repo", "C:foo", true))

        assertFalse(HostPath.isAbsolute("C:", true))
        assertEquals("C:", HostPath.normalize("C:", true))
        assertEquals("C:/repo", HostPath.resolve("C:/repo", "C:", true))
        assertEquals("C:/repo", HostPath.resolve("C:/repo", "c:", true))
        assertEquals("C:/repo/sub", HostPath.resolve("C:/repo", "C:sub", true))

        assertTrue(HostPath.isAbsolute("C:/foo", true))
        assertEquals("C:/foo", HostPath.normalize("C:/foo", true))
        assertEquals("C:/foo", HostPath.resolve("C:/repo", "C:/foo", true))

        assertTrue(HostPath.isAbsolute("C:\\foo", true))
        assertEquals("C:/foo", HostPath.normalize("C:\\foo", true))
        assertEquals("C:/foo", HostPath.resolve("C:/repo", "C:\\foo", true))
    }

    @Test
    fun windowsRootRelativePathsInheritTheBaseRoot() {
        assertEquals("C:/foo", HostPath.resolve("C:/repo", "\\foo", true))
        assertEquals("C:/foo", HostPath.resolve("C:/repo", "/foo", true))
        assertEquals("C:/foo", HostPath.resolve("C:/repo/sub", "\\foo", true))
        assertEquals("//server/share/foo", HostPath.resolve("//server/share/dir", "\\foo", true))
        assertEquals("D:/other", HostPath.resolve("C:/repo", "D:/other", true))
        assertTrue(HostPath.isAbsolute("\\foo", true))
        assertFalse(HostPath.isAbsolute("\\foo", false))
    }

    @Test
    fun posixDuplicateLeadingSlashesCollapse() {
        assertEquals("/a/b", HostPath.normalize("//a/b", windows = false))
        assertEquals("/a", HostPath.normalize("//a/b/..", windows = false))
        assertEquals("/", HostPath.normalize("//", windows = false))
        assertFalse(HostPath.isRoot("//a/b", windows = false))
        assertEquals("/a/b", HostPath.resolve("/base", "//a/b", windows = false))
        assertEquals("//a/b", HostPath.normalize("//a/b", windows = true))
        assertTrue(HostPath.isRoot("//server/share", windows = true))
    }

    @Test
    fun uncPathsUseServerShareAsRoot() {
        assertEquals("//server/share", HostPath.normalize("//server/share/..", windows = true))
        assertEquals(
            "//server/share",
            HostPath.normalize("//server/share/a/../..", windows = true)
        )
        assertEquals(
            "//server/share",
            HostPath.normalize("\\\\server\\share\\..", windows = true)
        )
        assertTrue(HostPath.isRoot("//server/share", windows = true))
        assertFalse(HostPath.isRoot("//server/share/dir", windows = true))
        assertEquals(null, HostPath.parent("//server/share", windows = true))
        assertEquals("//server/share", HostPath.parent("//server/share/dir", windows = true))
        assertEquals(null, HostPath.fileName("//server/share", windows = true))
        assertEquals("dir", HostPath.fileName("//server/share/dir", windows = true))
        assertEquals("//server/share/x", HostPath.resolveSibling("//server/share", "x", windows = true))
        assertEquals(
            "//server/share/dir/x",
            HostPath.resolveSibling("//server/share/dir/file", "x", windows = true)
        )
        assertEquals("//server/share/dir", HostPath.resolve("//server/share", "dir", windows = true))
        assertTrue(HostPath.isWindowsPath("//server/share"))
        assertTrue(HostPath.isWindowsPath("\\\\server\\share"))
        assertTrue(HostPath.isWindowsPath("C:/repo"))
    }
}
