package org.kgit.core.testing

actual fun <T> runUnderTest(block: () -> T): T = block()
