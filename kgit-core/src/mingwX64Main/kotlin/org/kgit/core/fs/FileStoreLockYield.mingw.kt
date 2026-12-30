package org.kgit.core.fs

import platform.windows.SwitchToThread

internal actual fun yieldFileStoreLockWait() {
    SwitchToThread()
}
