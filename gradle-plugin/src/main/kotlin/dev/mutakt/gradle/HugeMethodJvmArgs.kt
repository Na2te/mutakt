package dev.mutakt.gradle

import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.process.CommandLineArgumentProvider

/** jvmArgs 목록을 통째로 교체해도 유지되는 기본값. 명시한 JVM 옵션은 사용자가 정한 대로 둠. */
abstract class HugeMethodJvmArgs : CommandLineArgumentProvider {
    @get:Input
    abstract val configuredArgs: ListProperty<String>

    override fun asArguments(): Iterable<String> =
        if (configuredArgs.get().any { it == "-XX:-DontCompileHugeMethods" || it == "-XX:+DontCompileHugeMethods" }) {
            emptyList()
        } else {
            listOf("-XX:-DontCompileHugeMethods")
        }
}
