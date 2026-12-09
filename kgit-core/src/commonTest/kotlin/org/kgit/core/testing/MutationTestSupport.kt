package org.kgit.core.testing

/**
 * Runs the action under test.
 *
 * On targets supported by mutflow (JVM, linuxX64, mingwX64) this activates
 * mutation testing for the block. Other targets simply execute the block, so
 * the shared test suite keeps working without a mutflow dependency.
 */
expect fun <T> runUnderTest(block: () -> T): T
