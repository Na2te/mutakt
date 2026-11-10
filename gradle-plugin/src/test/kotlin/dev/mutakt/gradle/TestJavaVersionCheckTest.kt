package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

class TestJavaVersionCheckTest {
    @Test
    fun `Java 11 runs the tests`() {
        assertDoesNotThrow { checkTestJavaVersion(11, "/jdk/11") }
    }

    @Test
    fun `an older Java stops mutate with the version found and the version needed`() {
        val error = assertThrows<GradleException> { checkTestJavaVersion(8, "/jdk/8") }
        assertTrue("Java 8 (/jdk/8)" in error.message!!, error.message)
        assertTrue("Java 11 or newer" in error.message!!, error.message)
    }
}
