package dev.mutakt.gradle

import org.gradle.util.GradleVersion
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GradleVersionCheckTest {
    @Test
    fun `the oldest supported Gradle passes`() {
        assertNull(gradleVersionProblem(GradleVersion.version("8.3")))
    }

    @Test
    fun `an older Gradle is told the version to use`() {
        val problem = gradleVersionProblem(GradleVersion.version("8.2.1"))!!
        assertTrue("needs Gradle 8.3 or newer" in problem, problem)
        assertTrue("8.2.1" in problem, problem)
    }
}
