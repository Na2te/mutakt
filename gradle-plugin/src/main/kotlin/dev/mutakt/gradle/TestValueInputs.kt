package dev.mutakt.gradle

import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.internal.TaskInputsInternal
import org.gradle.api.internal.provider.DefaultValueSourceProviderFactory.ValueSourceProvider
import org.gradle.api.internal.tasks.TaskDependencyContainer
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.internal.properties.PropertyValue
import org.gradle.internal.properties.PropertyVisitor
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

internal const val UNTRACKED_VALUE = "untracked"

/** Capture inputs.property registrations without asking Gradle to evaluate the entire Test during configuration. */
internal class TestValueInputs {
    private val fixed = sortedMapOf<String, String>()
    private val deferred = sortedMapOf<String, Provider<String>>()

    fun bind(test: Test, configurationCache: Boolean): List<TaskDependencyContainer> {
        val producers = mutableListOf<TaskDependencyContainer>()
        try {
            (test.inputs as TaskInputsInternal).visitRegisteredProperties(object : PropertyVisitor {
                override fun visitInputProperty(propertyName: String, value: PropertyValue, optional: Boolean) {
                    // For a registered property this is StaticValue.call(), which returns the original Provider intact.
                    val raw = value.call()
                    if (raw is Provider<*>) {
                        producers += value.taskDependencies
                        // Gradle serializes arbitrary Provider.map chains by evaluating them. A transform
                        // may read a producer's output before it exists. ValueSource providers carry a
                        // recreatable execution-time computation; opaque chains must invalidate reuse.
                        if (!configurationCache || raw is ValueSourceProvider<*, *>) {
                            deferred[propertyName] = raw.map { item -> valueDigest(item) ?: UNTRACKED_VALUE }
                        } else fixed[propertyName] = UNTRACKED_VALUE
                    } else {
                        fixed[propertyName] = valueDigest(raw) ?: UNTRACKED_VALUE
                    }
                }
            })
        } catch (_: Exception) {
            fixed[""] = UNTRACKED_VALUE
        } catch (_: LinkageError) {
            // A different Gradle registration API must not silently enable reuse.
            fixed[""] = UNTRACKED_VALUE
        }
        return producers
    }

    fun hashes(): Map<String, String> = fixed + deferred.mapValues { (_, provider) ->
        try { provider.orNull ?: UNTRACKED_VALUE } catch (_: Exception) { UNTRACKED_VALUE }
    }
}

/** Each nested value is a fixed-width digest; type tags distinguish e.g. a string from a number or an array. */
internal fun valueDigest(value: Any?, depth: Int = 0): String? {
    if (depth > 32) return null // cyclic or excessively nested inputs
    fun nested(item: Any?) = valueDigest(item, depth + 1)
    val text = when (value) {
        null -> "null"
        is String, is Char, is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double,
        is java.math.BigInteger, is java.math.BigDecimal -> "${value.javaClass.name}:$value"
        is Enum<*> -> "${value.declaringJavaClass.name}:${value.name}"
        is File -> "file:${value.path}"
        is RegularFile -> "regular-file:${value.asFile.path}"
        is Directory -> "directory:${value.asFile.path}"
        is Map<*, *> -> "map:" + value.entries.map { (k, v) ->
            (nested(k) ?: return null) + (nested(v) ?: return null)
        }.sorted().joinToString("")
        is Set<*> -> "set:" + value.map { nested(it) ?: return null }.sorted().joinToString("")
        is List<*> -> "list:" + value.map { nested(it) ?: return null }.joinToString("")
        else -> {
            if (!value.javaClass.isArray) return null
            val items = (0 until java.lang.reflect.Array.getLength(value)).map {
                nested(java.lang.reflect.Array.get(value, it)) ?: return null
            }
            value.javaClass.name + ":" + items.joinToString("")
        }
    }
    // JVM strings may contain unpaired surrogates. UTF-8 encoding would replace them with the same byte.
    val digest = MessageDigest.getInstance("SHA-256")
    for (ch in text) {
        digest.update((ch.code ushr 8).toByte())
        digest.update(ch.code.toByte())
    }
    return HexFormat.of().formatHex(digest.digest())
}
