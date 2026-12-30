package org.kgit.core.fs

import platform.posix.sched_yield

internal actual fun yieldFileStoreLockWait() {
    sched_yield()
}
