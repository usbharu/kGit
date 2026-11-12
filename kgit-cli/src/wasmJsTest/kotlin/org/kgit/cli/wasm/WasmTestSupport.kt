@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package org.kgit.cli.wasm

/**
 * Small Node helpers used only by wasmJsTest.
 *
 * They intentionally stay outside the production interop file so the CLI
 * binary does not link test-only `child_process`/`os` code.
 */
@JsFun(
    """(prefix) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const os = process.getBuiltinModule('os');
            const path = process.getBuiltinModule('path');
            return 'P|' + fs.mkdtempSync(path.join(os.tmpdir(), prefix));
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun wasmTestTempDirectory(prefix: String): String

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
internal external fun wasmTestDeleteRecursively(path: String): String

/**
 * Runs `git fsck --strict` in [cwd].
 *
 * Returns `""` when git cannot be started, `"status|stdout|stderr"` otherwise.
 */
@JsFun(
    """(cwd) => {
        try {
            const childProcess = process.getBuiltinModule('child_process');
            const result = childProcess.spawnSync('git', ['fsck', '--strict'], {
                cwd: cwd,
                encoding: 'utf8'
            });
            if (result.error) return '';
            return String(result.status) + '|' + (result.stdout || '') + '|' +
                (result.stderr || '');
        } catch (e) {
            return '';
        }
    }"""
)
internal external fun wasmTestGitFsck(cwd: String): String

/** Writes text through Node directly, including hidden `.git` files. */
@JsFun(
    """(path, text) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const pathModule = process.getBuiltinModule('path');
            fs.mkdirSync(pathModule.dirname(path), { recursive: true });
            fs.writeFileSync(path, text, 'utf8');
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun wasmTestWriteText(path: String, text: String): String

internal fun wasmTestTempRoot(prefix: String): String {
    val encoded = wasmTestTempDirectory(prefix)
    if (encoded.startsWith("E|")) {
        throw IllegalStateException("could not create test temp directory: $encoded")
    }
    return encoded.substringAfter("P|")
}

internal fun wasmTestCleanup(path: String) {
    val result = wasmTestDeleteRecursively(path)
    if (result.startsWith("E|")) {
        throw IllegalStateException("could not clean up $path: $result")
    }
}
