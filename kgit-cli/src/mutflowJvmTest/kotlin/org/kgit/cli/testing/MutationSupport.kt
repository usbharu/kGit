package org.kgit.cli.testing

import io.github.anschnapp.mutflow.MutFlow

typealias MutationTest = io.github.anschnapp.mutflow.junit.MutFlowTest

fun <T> runUnderTest(block: () -> T): T = MutFlow.underTest { block() }
