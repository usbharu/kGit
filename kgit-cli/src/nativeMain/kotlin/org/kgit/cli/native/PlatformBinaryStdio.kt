package org.kgit.cli.native

/**
 * Switches the process's standard streams into binary mode.
 *
 * Windows C runtimes default `stdin`/`stdout`/`stderr` to text mode, which
 * translates CRLF and treats `0x1A` as end-of-file. kGit passes raw byte
 * streams through those descriptors (for example `hash-object --stdin` and
 * `cat-file`), so the MinGW target switches them to `_O_BINARY` before the
 * first read or write. POSIX targets have no text mode and implement this as
 * a no-op.
 */
internal expect fun ensureBinaryStdio()
