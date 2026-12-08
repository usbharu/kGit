package org.kgit.cli.testing

annotation class MutationTest

fun <T> runUnderTest(block: () -> T): T = block()
