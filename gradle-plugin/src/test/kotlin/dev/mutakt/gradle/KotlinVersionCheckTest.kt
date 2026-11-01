package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

class KotlinVersionCheckTest {
    @Test
    fun `the Kotlin version mutakt was built for passes`() {
        assertDoesNotThrow { checkKotlinVersion("2.4.21", builtFor = "2.4.21") }
    }

    @Test
    fun `another Kotlin version stops the build with the version to use`() {
        val error = assertThrows<GradleException> { checkKotlinVersion("2.3.20", builtFor = "2.4.21") }
        assertTrue("Kotlin 2.4.21" in error.message!!, error.message)
        assertTrue("2.3.20" in error.message!!, error.message)
    }
}
