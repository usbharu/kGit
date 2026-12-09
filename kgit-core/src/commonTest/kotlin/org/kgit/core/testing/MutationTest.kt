package org.kgit.core.testing

/**
 * Marks a shared test class for mutation testing on supported targets.
 *
 * On the JVM this maps to mutflow's JUnit 6 annotation. On targets without a
 * mutflow runtime it is a no-op annotation, so the same test class keeps
 * running normally everywhere.
 */
expect annotation class MutationTest()
