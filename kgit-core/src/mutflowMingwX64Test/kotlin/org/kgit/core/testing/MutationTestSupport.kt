package org.kgit.core.testing

import io.github.anschnapp.mutflow.MutFlow

actual fun <T> runUnderTest(block: () -> T): T = MutFlow.underTest { block() }
