@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package org.kgit.cli.wasm

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException

/**
 * Synchronous Node.js filesystem bindings for the Wasm host.
 *
 * Okio publishes common and wasmJs metadata, but no wasmJs
 * `okio-nodefilesystem` artifact. The Wasm CLI therefore talks to Node's
 * built-in modules directly. `process.getBuiltinModule` is used instead of
 * `require`, so the bindings work from the generated ES module without adding
 * a CommonJS dependency.
 *
 * Results cross the Wasm/JS boundary as small strings:
 *
 * - `M|type|size|mtime|mode` for metadata (`type` 1=file, 2=directory,
 *   3=symlink, 0=other);
 * - `L|base64-name|type|size|mtime` records separated by `\n` for listings;
 * - `R|base64` for binary payloads and symbolic-link targets;
 * - `K` on success, `X` when an exclusive create lost the race;
 * - `E|code|message` for a Node error.
 *
 * Binary data is always carried as base64, so NUL bytes, invalid UTF-8 object
 * payloads, and `-z` path records are never transcoded.
 */
internal const val NODE_FS_ERROR_PREFIX = "E|"

internal class NodeFileSystemException(message: String) : RuntimeException(message)

internal data class NodeMetadata(
    val type: Int,
    val size: Long,
    val lastModified: Long,
    val mode: Int
) {
    val isFile: Boolean get() = type == TYPE_FILE
    val isDirectory: Boolean get() = type == TYPE_DIRECTORY
    val isSymbolicLink: Boolean get() = type == TYPE_SYMLINK

    companion object {
        const val TYPE_FILE = 1
        const val TYPE_DIRECTORY = 2
        const val TYPE_SYMLINK = 3
        const val TYPE_OTHER = 0
    }
}

internal data class NodeError(val code: String, val message: String)

internal fun nodeError(encoded: String): NodeError? {
    if (!encoded.startsWith(NODE_FS_ERROR_PREFIX)) return null
    val code = encoded.substring(NODE_FS_ERROR_PREFIX.length).substringBefore('|')
    val message = encoded.substringAfter('|', "")
    return NodeError(code, message)
}

internal fun isMissingNodeError(error: NodeError): Boolean =
    error.code == "ENOENT" || error.code == "ENOTDIR"

internal fun throwNodeError(path: String, encoded: String): Nothing {
    val error = nodeError(encoded)
        ?: throw NodeFileSystemException("unexpected Node filesystem result: $encoded")
    if (isMissingNodeError(error)) throw NoSuchFileException(path)
    throw NodeFileSystemException("${error.code}: ${error.message}")
}

internal fun decodeNodeMetadata(path: String, encoded: String): NodeMetadata {
    if (encoded.startsWith(NODE_FS_ERROR_PREFIX)) throwNodeError(path, encoded)
    val parts = encoded.split('|')
    if (parts.size != 5 || parts[0] != "M") {
        throw NodeFileSystemException("unexpected Node metadata result: $encoded")
    }
    return NodeMetadata(
        type = parts[1].toIntOrNull() ?: NodeMetadata.TYPE_OTHER,
        size = parts[2].toLongOrNull() ?: 0L,
        lastModified = parts[3].toLongOrNull() ?: 0L,
        mode = parts[4].toIntOrNull() ?: 0
    )
}

internal fun decodeNodeMetadataOrNull(path: String, encoded: String): NodeMetadata? {
    val error = nodeError(encoded)
    if (error != null) {
        if (isMissingNodeError(error)) return null
        throw NodeFileSystemException("${error.code}: ${error.message}")
    }
    return decodeNodeMetadata(path, encoded)
}

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeNodeBytes(path: String, encoded: String): ByteArray {
    if (encoded.startsWith(NODE_FS_ERROR_PREFIX)) throwNodeError(path, encoded)
    if (!encoded.startsWith("R|")) {
        throw NodeFileSystemException("unexpected Node read result: $encoded")
    }
    return try {
        Base64.decode(encoded.substring(2))
    } catch (failure: IllegalArgumentException) {
        throw NodeFileSystemException(
            "Node returned invalid base64 for $path: ${failure.message}"
        )
    }
}

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeNodeLimitedBytes(path: String, maxBytes: Long, encoded: String): ByteArray {
    val error = nodeError(encoded)
    if (error != null) {
        if (isMissingNodeError(error)) throw NoSuchFileException(path)
        if (error.code == "ETOOLARGE") {
            val fallback = if (maxBytes == Long.MAX_VALUE) maxBytes else maxBytes + 1
            val observed = error.message.substringBefore('|').toLongOrNull() ?: fallback
            throw FileTooLargeException(path, observed, maxBytes)
        }
        throw NodeFileSystemException("${error.code}: ${error.message}")
    }
    if (!encoded.startsWith("R|")) {
        throw NodeFileSystemException("unexpected Node read result: $encoded")
    }
    val bytes = try {
        Base64.decode(encoded.substring(2))
    } catch (failure: IllegalArgumentException) {
        throw NodeFileSystemException(
            "Node returned invalid base64 for $path: ${failure.message}"
        )
    }
    if (bytes.size.toLong() > maxBytes) {
        throw FileTooLargeException(path, bytes.size.toLong(), maxBytes)
    }
    return bytes
}

internal fun decodeNodeUnit(path: String, encoded: String) {
    if (encoded == "K") return
    if (encoded.startsWith(NODE_FS_ERROR_PREFIX)) throwNodeError(path, encoded)
    throw NodeFileSystemException("unexpected Node write result: $encoded")
}

internal fun decodeNodeCreate(path: String, encoded: String): Boolean = when {
    encoded == "K" -> true
    encoded == "X" -> false
    encoded.startsWith(NODE_FS_ERROR_PREFIX) -> throwNodeError(path, encoded)
    else -> throw NodeFileSystemException("unexpected Node create result: $encoded")
}

@OptIn(ExperimentalEncodingApi::class)
internal fun nodeNameFromBase64(encoded: String): String {
    val bytes = try {
        Base64.decode(encoded)
    } catch (failure: IllegalArgumentException) {
        throw NodeFileSystemException("Node returned an invalid file name: ${failure.message}")
    }
    return bytes.decodeToString()
}

/** Metadata that follows a symbolic link, used by host path queries. */
internal fun nodeFollowedMetadata(path: String): NodeMetadata? =
    decodeNodeMetadataOrNull(path, nodeStat(path))

@JsFun(
    "() => process.cwd()"
)
internal external fun nodeCwd(): String

@JsFun(
    "() => process.platform"
)
internal external fun nodePlatform(): String

@JsFun(
    "(name) => { const value = process.env[name]; return value === undefined ? null : value; }"
)
internal external fun nodeGetEnv(name: String): String?

@JsFun(
    "() => process.argv.slice(2).join('\\u0000')"
)
internal external fun nodeCommandLineArgs(): String

@JsFun(
    "() => Date.now()"
)
internal external fun nodeNowMillis(): Double

@JsFun(
    "() => -new Date().getTimezoneOffset()"
)
internal external fun nodeOffsetMinutes(): Int

@JsFun(
    "(code) => process.exit(code)"
)
internal external fun nodeExit(code: Int)

@JsFun(
    """() => {
        try {
            const fs = process.getBuiltinModule('fs');
            const data = fs.readFileSync(0);
            return 'R|' + data.toString('base64');
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeReadStdin(): String

@JsFun(
    """(fd, dataBase64) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const { Buffer } = process.getBuiltinModule('buffer');
            const data = Buffer.from(dataBase64, 'base64');
            let offset = 0;
            while (offset < data.length) {
                const written = fs.writeSync(fd, data, offset, data.length - offset);
                if (written <= 0) {
                    return 'E|EIO|short write to file descriptor ' + fd;
                }
                offset += written;
            }
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeWriteFd(fd: Int, dataBase64: String): String

@JsFun(
    """(prefix) => {
        try {
            const fs = process.getBuiltinModule('fs');
            return 'P|' + fs.mkdtempSync(prefix);
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeMkdtemp(prefix: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const st = fs.lstatSync(path);
            const type = st.isFile() ? 1 : st.isDirectory() ? 2 : st.isSymbolicLink() ? 3 : 0;
            return 'M|' + type + '|' + st.size + '|' + Math.trunc(st.mtimeMs) + '|' + st.mode;
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeLstat(path: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const st = fs.statSync(path);
            const type = st.isFile() ? 1 : st.isDirectory() ? 2 : st.isSymbolicLink() ? 3 : 0;
            return 'M|' + type + '|' + st.size + '|' + Math.trunc(st.mtimeMs) + '|' + st.mode;
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeStat(path: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            return 'P|' + fs.realpathSync(path);
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeRealpath(path: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const data = fs.readFileSync(path);
            return 'R|' + data.toString('base64');
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeReadFile(path: String): String

@JsFun(
    """(path, maxBytesText) => {
        let fd = -1;
        try {
            const fs = process.getBuiltinModule('fs');
            const { Buffer } = process.getBuiltinModule('buffer');
            const maxBytes = Number(maxBytesText);
            fd = fs.openSync(path, 'r');
            const chunks = [];
            const chunkSize = 64 * 1024;
            let total = 0;
            while (total <= maxBytes) {
                const remaining = maxBytes === Number.MAX_SAFE_INTEGER
                    ? chunkSize
                    : Math.min(chunkSize, maxBytes + 1 - total);
                if (remaining <= 0) break;
                const buffer = Buffer.allocUnsafe(remaining);
                const read = fs.readSync(fd, buffer, 0, remaining, null);
                if (read <= 0) break;
                total += read;
                if (total > maxBytes) {
                    return 'E|ETOOLARGE|' + total;
                }
                chunks.push(buffer.subarray(0, read));
            }
            return 'R|' + Buffer.concat(chunks, total).toString('base64');
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        } finally {
            if (fd >= 0) {
                try { process.getBuiltinModule('fs').closeSync(fd); } catch (_) {}
            }
        }
    }"""
)
internal external fun nodeReadFileLimited(path: String, maxBytesText: String): String

@JsFun(
    """(path, offsetText, length) => {
        let fd = -1;
        try {
            const fs = process.getBuiltinModule('fs');
            const { Buffer } = process.getBuiltinModule('buffer');
            const offset = Number(offsetText);
            fd = fs.openSync(path, 'r');
            const st = fs.fstatSync(fd);
            if (!Number.isSafeInteger(offset) || offset < 0 || length < 0 ||
                offset > st.size || length > st.size - offset) {
                return 'E|ERANGE|range offset=' + offsetText + ' length=' + length +
                    ' is outside ' + path + ' (size ' + st.size + ')';
            }
            const data = Buffer.allocUnsafe(length);
            let total = 0;
            while (total < length) {
                const read = fs.readSync(fd, data, total, length - total, offset + total);
                if (read <= 0) {
                    return 'E|EIO|unexpected end of file while reading ' + path;
                }
                total += read;
            }
            return 'R|' + data.toString('base64');
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        } finally {
            if (fd >= 0) {
                try { process.getBuiltinModule('fs').closeSync(fd); } catch (_) {}
            }
        }
    }"""
)
internal external fun nodeReadRange(path: String, offsetText: String, length: Int): String

@JsFun(
    """(path, dataBase64, executable) => {
        let temporary = null;
        try {
            const fs = process.getBuiltinModule('fs');
            const pathModule = process.getBuiltinModule('path');
            const { Buffer } = process.getBuiltinModule('buffer');
            const parent = pathModule.dirname(path);
            fs.mkdirSync(parent, { recursive: true });
            const lstatOrNull = (target) => {
                try { return fs.lstatSync(target); }
                catch (e) {
                    if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) return null;
                    throw e;
                }
            };
            const existing = lstatOrNull(path);
            if (existing && existing.isDirectory()) {
                return 'E|EISDIR|cannot write to a directory: ' + path;
            }
            if (existing && existing.isSymbolicLink()) {
                return 'E|ELOOP|refusing to write through symbolic link: ' + path;
            }
            temporary = pathModule.join(
                parent,
                '.kgit-' + process.pid + '-' + Date.now().toString(36) + '-' +
                    Math.random().toString(36).slice(2) + '.tmp'
            );
            const data = Buffer.from(dataBase64, 'base64');
            // Let the umask decide the base mode, then add the owner execute
            // bit without widening group/other permissions.
            fs.writeFileSync(temporary, data, { mode: 0o644, flag: 'wx' });
            if (executable) {
                const current = fs.statSync(temporary).mode & 0o7777;
                fs.chmodSync(temporary, current | 0o100);
            }
            try {
                fs.renameSync(temporary, path);
                temporary = null;
            } catch (renameError) {
                const retryableCodes = new Set(['EEXIST', 'ENOTEMPTY', 'EISDIR']);
                if (!renameError || !retryableCodes.has(renameError.code)) {
                    throw renameError;
                }
                if (pathModule.dirname(temporary) !== pathModule.dirname(path)) {
                    throw renameError;
                }
                const temporaryMetadata = lstatOrNull(temporary);
                if (!temporaryMetadata || temporaryMetadata.isDirectory()) {
                    throw renameError;
                }
                const target = lstatOrNull(path);
                if (!target || target.isDirectory()) throw renameError;
                fs.unlinkSync(path);
                fs.renameSync(temporary, path);
                temporary = null;
            }
            return 'K';
        } catch (e) {
            if (temporary !== null) {
                try { process.getBuiltinModule('fs').unlinkSync(temporary); } catch (_) {}
            }
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeWriteFileAtomic(path: String, dataBase64: String, executable: Boolean): String

@JsFun(
    """(path, dataBase64, executable) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const pathModule = process.getBuiltinModule('path');
            const { Buffer } = process.getBuiltinModule('buffer');
            fs.mkdirSync(pathModule.dirname(path), { recursive: true });
            try {
                fs.writeFileSync(path, Buffer.from(dataBase64, 'base64'), {
                    flag: 'wx',
                    mode: 0o644
                });
            } catch (e) {
                if (e && e.code === 'EEXIST') return 'X';
                throw e;
            }
            if (executable) {
                const current = fs.statSync(path).mode & 0o7777;
                fs.chmodSync(path, current | 0o100);
            }
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeCreateNew(path: String, dataBase64: String, executable: Boolean): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            fs.mkdirSync(path, { recursive: true });
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeMkdirs(path: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const pathModule = process.getBuiltinModule('path');
            const { Buffer } = process.getBuiltinModule('buffer');
            const names = fs.readdirSync(path);
            const records = [];
            for (const name of names) {
                if (name === '.' || name === '..') continue;
                const st = fs.lstatSync(pathModule.join(path, name));
                const type = st.isFile() ? 1 : st.isDirectory() ? 2 : st.isSymbolicLink() ? 3 : 0;
                records.push(
                    Buffer.from(name, 'utf8').toString('base64') + '|' + type + '|' +
                    st.size + '|' + Math.trunc(st.mtimeMs)
                );
            }
            return 'L|' + records.join('\n');
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeListDirectory(path: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const st = fs.lstatSync(path);
            if (st.isDirectory()) {
                fs.rmdirSync(path);
            } else {
                fs.unlinkSync(path);
            }
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeDelete(path: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            fs.rmSync(path, { recursive: true, force: true });
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeDeleteRecursively(path: String): String

@JsFun(
    """(source, target, replaceExisting) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const pathModule = process.getBuiltinModule('path');
            const lstatOrNull = (path) => {
                try { return fs.lstatSync(path); }
                catch (e) {
                    if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) return null;
                    throw e;
                }
            };
            fs.mkdirSync(pathModule.dirname(target), { recursive: true });
            if (!replaceExisting) {
                const existing = lstatOrNull(target);
                if (existing) {
                    return 'E|EEXIST|target already exists: ' + target;
                }
            }
            try {
                fs.renameSync(source, target);
            } catch (renameError) {
                if (!replaceExisting) throw renameError;
                // Only retry when the source still exists, the move stays
                // within one parent and the failure is a destination file
                // collision. Permission failures, cross-parent moves, missing
                // sources and directories must leave the destination untouched.
                const retryableCodes = new Set([
                    'EEXIST', 'ENOTEMPTY', 'EISDIR'
                ]);
                if (!renameError || !retryableCodes.has(renameError.code)) {
                    throw renameError;
                }
                if (pathModule.dirname(source) !== pathModule.dirname(target)) {
                    throw renameError;
                }
                const sourceMetadata = lstatOrNull(source);
                if (!sourceMetadata || sourceMetadata.isDirectory()) throw renameError;
                const existing = lstatOrNull(target);
                if (!existing || existing.isDirectory()) throw renameError;
                fs.unlinkSync(target);
                fs.renameSync(source, target);
            }
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeMove(source: String, target: String, replaceExisting: Boolean): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const { Buffer } = process.getBuiltinModule('buffer');
            const target = fs.readlinkSync(path, { encoding: 'buffer' });
            return 'R|' + target.toString('base64');
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeReadSymbolicLink(path: String): String

@JsFun(
    """(path, target) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const pathModule = process.getBuiltinModule('path');
            const lstatOrNull = (candidate) => {
                try { return fs.lstatSync(candidate); }
                catch (e) {
                    if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) return null;
                    throw e;
                }
            };
            fs.mkdirSync(pathModule.dirname(path), { recursive: true });
            const existing = lstatOrNull(path);
            if (existing && existing.isDirectory()) {
                return 'E|EISDIR|cannot replace a directory with a symbolic link: ' + path;
            }
            if (existing) fs.unlinkSync(path);
            fs.symlinkSync(target, path);
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeWriteSymbolicLink(path: String, target: String): String

@JsFun(
    """(path, targetBase64) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const pathModule = process.getBuiltinModule('path');
            const { Buffer } = process.getBuiltinModule('buffer');
            const lstatOrNull = (candidate) => {
                try { return fs.lstatSync(candidate); }
                catch (e) {
                    if (e && (e.code === 'ENOENT' || e.code === 'ENOTDIR')) return null;
                    throw e;
                }
            };
            fs.mkdirSync(pathModule.dirname(path), { recursive: true });
            const existing = lstatOrNull(path);
            if (existing && existing.isDirectory()) {
                return 'E|EISDIR|cannot replace a directory with a symbolic link: ' + path;
            }
            if (existing) fs.unlinkSync(path);
            fs.symlinkSync(Buffer.from(targetBase64, 'base64'), path);
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeWriteSymbolicLinkBytes(path: String, targetBase64: String): String

@JsFun(
    """(path, executable) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const st = fs.statSync(path);
            const current = st.mode & 0o7777;
            const updated = executable ? (current | 0o100) : (current & ~0o100);
            fs.chmodSync(path, updated);
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeSetExecutable(path: String, executable: Boolean): String
