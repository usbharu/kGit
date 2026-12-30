package org.kgit.cli.js

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@JsModule("node:process")
internal external object NodeProcess {
    fun cwd(): String
    val platform: String
    fun exit(code: Int)
}

@JsModule("node:fs")
internal external object NodeFs {
    fun readFileSync(path: String, encoding: String): String
    fun readFileSync(fd: Int, encoding: String): String
    fun writeFileSync(path: String, data: String, encoding: String)
    fun writeSync(fd: Int, buffer: NodeBuffer): Int
    fun mkdtempSync(prefix: String): String
    fun statSync(path: String): NodeStats
    fun lstatSync(path: String): NodeStats
    fun chmodSync(path: String, mode: Int)
    fun readlinkSync(path: String, encoding: String): String
    fun symlinkSync(target: String, path: String)
    fun readdirSync(path: String): Array<String>
    fun openSync(path: String, flags: String): Int
    fun readSync(fd: Int, buffer: NodeBuffer, offset: Int, length: Int, position: Double): Int
    fun closeSync(fd: Int)
    fun mkdirSync(path: String): Unit
    fun renameSync(oldPath: String, newPath: String)
    fun unlinkSync(path: String)
    fun rmdirSync(path: String)
    fun realpathSync(path: String): String
}

@JsModule("node:buffer")
internal external object NodeBufferModule {
    val Buffer: NodeBufferStatic
}

internal external interface NodeBufferStatic {
    fun from(data: String, encoding: String): NodeBuffer
    fun alloc(size: Int): NodeBuffer
}

internal external interface NodeBuffer {
    fun toString(encoding: String): String
    fun subarray(start: Int, end: Int): NodeBuffer
}

internal external interface NodeStats {
    val mode: Int
    val size: Double
    val mtimeMs: Double
    fun isFile(): Boolean
    fun isDirectory(): Boolean
    fun isSymbolicLink(): Boolean
}

@JsFun("(name) => process.env[name]")
internal external fun nodeGetEnv(name: String): String?

@JsFun("() => process.argv.slice(2)")
internal external fun nodeCommandLineArgs(): Array<String>

@JsFun("() => -new Date().getTimezoneOffset()")
internal external fun nodeOffsetMinutes(): Int

@JsFun("(e) => { try { return e && typeof e.code === 'string' ? e.code : ''; } catch (_) { return ''; } }")
internal external fun nodeErrorCode(error: Any?): String

@OptIn(ExperimentalEncodingApi::class)
internal fun ByteArray.toNodeBase64(): String = Base64.encode(this)

@OptIn(ExperimentalEncodingApi::class)
internal fun String.fromNodeBase64(): ByteArray = Base64.decode(this)

internal fun NodeFs.readBase64(path: String): String = readFileSync(path, "base64")

internal fun NodeFs.writeBase64(path: String, data: ByteArray) {
    writeFileSync(path, data.toNodeBase64(), "base64")
}

internal fun NodeFs.readStdinBase64(): ByteArray = readFileSync(0, "base64").fromNodeBase64()

internal fun NodeFs.writeToFd(fd: Int, data: ByteArray) {
    if (data.isEmpty()) return
    writeSync(fd, NodeBufferModule.Buffer.from(data.toNodeBase64(), "base64"))
}
