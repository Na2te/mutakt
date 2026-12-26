package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class KotlinVersionCheckTest {
    @Test
    fun `each supported Kotlin version has its own compiler plugin`() {
        assertEquals("mutakt-compiler-plugin", compilerArtifactFor("2.4.21"))
        assertEquals("mutakt-compiler-plugin-kotlin-2.5.0", compilerArtifactFor("2.5.0"))
        assertEquals("mutakt-compiler-plugin", MutaktKotlinSupportPlugin().getPluginArtifact().artifactId)
    }

    @Test
    fun `another Kotlin version stops the build with the version to use`() {
        for (version in listOf("2.3.20", "2.4.20", "2.5.0-RC", "2.5.1")) {
            val error = assertThrows<GradleException> { compilerArtifactFor(version) }
            assertTrue("Kotlin 2.4.21 and 2.5.0" in error.message!!, error.message)
            assertTrue("uses Kotlin $version" in error.message!!, error.message)
        }
    }
}
