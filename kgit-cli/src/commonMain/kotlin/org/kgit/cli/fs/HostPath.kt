package org.kgit.cli.fs

/**
 * Lexical path operations for hosts that represent paths as strings.
 *
 * JVM hosts keep using `java.nio.file.Path`. JS and Native hosts share these
 * helpers so POSIX (`/home/me`) and Windows (`C:\work`, `C:/work`) paths follow
 * the same rules. All operations are purely lexical: they never touch the
 * filesystem and never resolve symbolic links.
 *
 * Paths produced by [normalize] and [resolve] use `/` separators. This is also
 * what Okio accepts on Windows, and it keeps repository-relative path handling
 * byte-for-byte identical across hosts.
 */
object HostPath {
    fun isAbsolute(path: String, windows: Boolean): Boolean {
        if (path.startsWith("/")) return true
        if (windows) {
            if (path.startsWith("\\")) return true
            return hasDrivePrefix(path) && path.length >= 3 &&
                (path[2] == '/' || path[2] == '\\')
        }
        return false
    }

    /** Returns an absolute or relative path without `.`, `..`, or duplicate separators. */
    fun normalize(path: String, windows: Boolean): String {
        require('\u0000' !in path) { "path must not contain NUL" }
        // On POSIX a backslash is an ordinary file-name character. Only Windows
        // hosts treat it as a separator.
        val unified = if (windows) path.replace('\\', '/') else path

        val absolute: Boolean
        val prefix: String
        var rest: String
        val unc: Boolean
        when {
            unified.startsWith("//") -> {
                absolute = true
                prefix = "//"
                rest = unified.substring(2)
                unc = true
            }
            windows && hasDriveRoot(unified) -> {
                absolute = true
                prefix = unified.substring(0, 2)
                rest = unified.substring(2)
                if (rest.startsWith("/")) rest = rest.substring(1)
                unc = false
            }
            unified.startsWith("/") -> {
                absolute = true
                prefix = ""
                rest = unified.substring(1)
                unc = false
            }
            else -> {
                absolute = false
                prefix = ""
                rest = unified
                unc = false
            }
        }

        val components = ArrayList<String>()
        for (component in rest.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    // A UNC path starts with `//server/share`; those two
                    // components are the share root and cannot be popped.
                    val protectedCount = if (unc) minOf(components.size, 2) else 0
                    if (components.size > protectedCount) {
                        components.removeAt(components.lastIndex)
                    } else if (!absolute) {
                        components.add("..")
                    }
                    // Above a filesystem root, `..` is clamped like POSIX/Windows
                    // lexical normalization does.
                }
                else -> components.add(component)
            }
        }
        val joined = components.joinToString("/")
        return when {
            !absolute -> joined.ifEmpty { "." }
            prefix == "//" -> if (joined.isEmpty()) "//" else "//$joined"
            prefix.isNotEmpty() -> if (joined.isEmpty()) "$prefix/" else "$prefix/$joined"
            joined.isEmpty() -> "/"
            else -> "/$joined"
        }
    }

    fun resolve(base: String, value: String, windows: Boolean): String {
        if (isAbsolute(value, windows) || (windows && hasDriveRoot(value))) {
            return normalize(value, windows)
        }
        val normalizedBase = normalize(base, windows)
        val separator = if (normalizedBase.endsWith("/")) "" else "/"
        return normalize("$normalizedBase$separator$value", windows)
    }

    fun parent(path: String, windows: Boolean): String? {
        val normalized = normalize(path, windows)
        if (isRoot(normalized, windows)) return null
        val index = normalized.lastIndexOf('/')
        return when {
            index < 0 -> null
            index == 0 -> "/"
            windows && index == 2 && hasDrivePrefix(normalized) -> normalized.substring(0, 3)
            else -> normalized.substring(0, index)
        }
    }

    fun fileName(path: String, windows: Boolean): String? {
        val normalized = normalize(path, windows)
        if (isRoot(normalized, windows)) return null
        val name = normalized.substringAfterLast('/')
        return name.ifEmpty { null }
    }

    fun isRoot(path: String, windows: Boolean): Boolean {
        val normalized = normalize(path, windows)
        if (normalized == "/") return true
        if (windows && normalized.length == 3 && hasDrivePrefix(normalized) &&
            normalized[2] == '/'
        ) {
            return true
        }
        if (normalized == "//") return true
        if (normalized.startsWith("//")) {
            // `//server/share` is the UNC share root. A partial UNC prefix such
            // as `//server` is also a root because it has no parent.
            return normalized.substring(2).split('/').count { it.isNotEmpty() } <= 2
        }
        return false
    }

    fun resolveSibling(path: String, name: String, windows: Boolean): String {
        val parent = parent(path, windows) ?: normalize(path, windows)
        return resolve(parent, name, windows)
    }

    fun isSamePath(left: String, right: String, windows: Boolean): Boolean =
        comparisonKey(normalize(left, windows), windows) ==
            comparisonKey(normalize(right, windows), windows)

    /** Component-aware prefix test; `/a/bc` is not inside `/a/b`. */
    fun pathStartsWith(path: String, prefix: String, windows: Boolean): Boolean {
        val normalizedPath = normalize(path, windows)
        val normalizedPrefix = normalize(prefix, windows)
        val left = comparisonKey(normalizedPath, windows)
        val right = comparisonKey(normalizedPrefix, windows)
        if (left == right) return true
        val stem = if (right.endsWith("/")) right else "$right/"
        return left.startsWith(stem)
    }

    /**
     * Returns [path] relative to [base] using `/` separators. Paths on different
     * roots return [path] unchanged; callers normally check [pathStartsWith]
     * first.
     */
    fun relativePath(base: String, path: String, windows: Boolean): String {
        val normalizedBase = normalize(base, windows)
        val normalizedPath = normalize(path, windows)
        if (rootKey(normalizedBase, windows) != rootKey(normalizedPath, windows)) {
            return normalizedPath
        }
        val baseSegments = segments(normalizedBase, windows)
        val pathSegments = segments(normalizedPath, windows)
        var common = 0
        while (common < baseSegments.size && common < pathSegments.size &&
            comparisonKey(baseSegments[common], windows) ==
            comparisonKey(pathSegments[common], windows)
        ) {
            common++
        }
        val result = ArrayList<String>()
        repeat(baseSegments.size - common) { result.add("..") }
        result.addAll(pathSegments.drop(common))
        return result.joinToString("/")
    }

    /** Returns true for `C:` or `C:/...`. */
    fun hasDrivePrefix(path: String): Boolean =
        path.length >= 2 && path[1] == ':' && path[0].isLetter()

    /**
     * Returns true for a drive root (`C:` or `C:/...`), but not for a
     * drive-relative path such as `C:foo`.
     */
    private fun hasDriveRoot(path: String): Boolean =
        hasDrivePrefix(path) &&
            (path.length == 2 || path[2] == '/' || path[2] == '\\')

    /** Returns true when [path] is a Windows UNC path (`//server/share` or `\\server\share`). */
    fun isUncPath(path: String): Boolean =
        path.startsWith("//") || path.startsWith("\\\\")

    /**
     * Returns true when [path] uses Windows path syntax: a drive letter or a
     * UNC prefix. This lets hosts that do not receive an explicit OS flag still
     * apply Windows rules to Windows-shaped paths.
     */
    fun isWindowsPath(path: String): Boolean =
        hasDrivePrefix(path) || isUncPath(path)

    private fun comparisonKey(path: String, windows: Boolean): String =
        if (windows) path.lowercase() else path

    private fun rootKey(path: String, windows: Boolean): String {
        val normalized = normalize(path, windows)
        return when {
            normalized == "/" -> "/"
            normalized.startsWith("//") -> normalized.split('/').take(4).joinToString("/")
            windows && hasDriveRoot(normalized) -> normalized.substring(0, 2).lowercase()
            else -> ""
        }
    }

    private fun segments(path: String, windows: Boolean): List<String> {
        val normalized = normalize(path, windows)
        val withoutRoot = when {
            normalized == "/" || normalized == "//" -> ""
            normalized.startsWith("//") -> normalized.substring(2)
            windows && hasDriveRoot(normalized) -> {
                val rest = normalized.substring(2)
                if (rest.startsWith("/")) rest.substring(1) else rest
            }
            normalized.startsWith("/") -> normalized.substring(1)
            else -> normalized
        }
        return withoutRoot.split('/').filter { it.isNotEmpty() }
    }
}
