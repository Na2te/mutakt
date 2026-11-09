package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.util.GradleVersion
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

class GradleVersionCheckTest {
    @Test
    fun `the oldest supported Gradle passes`() {
        assertDoesNotThrow { checkGradleVersion(GradleVersion.version("8.3")) }
    }

    @Test
    fun `an older Gradle stops the build with the version to use`() {
        val error = assertThrows<GradleException> { checkGradleVersion(GradleVersion.version("8.2.1")) }
        assertTrue("needs Gradle 8.3 or newer" in error.message!!, error.message)
        assertTrue("8.2.1" in error.message!!, error.message)
    }
}
