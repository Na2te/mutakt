package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junit.JUnitOptions
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.api.tasks.testing.testng.TestNGOptions
import org.gradle.util.GradleVersion
import java.io.File
import java.io.IOException
import java.lang.module.InvalidModuleDescriptorException
import java.lang.module.ModuleDescriptor
import java.net.JarURLConnection
import java.net.URLClassLoader

/** 확인할 수 없는 네이티브 설정은 auto에서 실제 Test로 보내고, 직접 실행을 강제한 경우 사유를 표시함. */
internal fun directFrameworkProblem(test: Test, checkAdapter: Boolean = true): String? {
    val framework = when (val options = test.options) {
        is JUnitPlatformOptions -> return null
        is JUnitOptions -> {
            if (options.includeCategories.isNotEmpty() || options.excludeCategories.isNotEmpty()) return "JUnit 4 categories"
            NativeFramework.JUNIT4
        }
        is TestNGOptions -> {
            options.nativeSelection()?.let { return it }
            NativeFramework.TESTNG
        }
        else -> return "unsupported test framework ${options.javaClass.name}"
    }
    if (!test.isScanForTestClasses) return "scanForTestClasses=false"
    if (!checkAdapter) return null
    val files = try {
        test.classpath.files
    } catch (_: GradleException) {
        // 실제 의존성 오류는 해당 모듈의 태스크 입력을 해석할 때 Gradle이 보고함.
        return "unresolved test runtime classpath"
    }
    // 같은 경로의 로컬 JAR이 교체되면 구성 캐시도 이 결과를 다시 비교해야 함.
    return test.project.providers.of(NativeAdapterProblem::class.java) { spec ->
        spec.parameters.classpath.set(files.toList())
        spec.parameters.framework.set(framework.name)
    }.orNull
}

internal abstract class NativeAdapterProblem : ValueSource<String, NativeAdapterProblem.Parameters> {
    interface Parameters : ValueSourceParameters {
        val classpath: ListProperty<File>
        val framework: Property<String>
    }

    override fun obtain(): String? {
        val framework = NativeFramework.valueOf(parameters.framework.get())
        val urls = parameters.classpath.get().map { it.toURI().toURL() }.toTypedArray()
        // 서비스와 메타데이터만 읽고 테스트 클래스는 빌드 JVM에 로드하지 않음.
        return URLClassLoader(urls, null).use(framework::problem)
    }
}

private fun TestNGOptions.nativeSelection(): String? = when {
    includeGroups.isNotEmpty() || excludeGroups.isNotEmpty() -> "TestNG groups"
    suiteXmlFiles.isNotEmpty() || suiteXmlWriter != null -> "TestNG suite XML"
    listeners.isNotEmpty() || isUseDefaultListeners -> "TestNG listeners"
    isPreserveOrder || isGroupByInstances -> "TestNG ordering"
    parallel != null || threadCount != -1 -> "TestNG parallel execution"
    GradleVersion.current() >= GradleVersion.version("8.7") && threadPoolFactoryClass != null -> "TestNG thread pool factory"
    GradleVersion.current() >= GradleVersion.version("8.9") && suiteThreadPoolSize.get() != 1 -> "TestNG suite thread pool"
    configFailurePolicy != "skip" || suiteName != "Gradle suite" || testName != "Gradle test" -> "TestNG suite settings"
    else -> null
}

private enum class NativeFramework(val engine: String, val provider: String, val api: String, val minimum: String) {
    JUNIT4("junit-vintage", "org.junit.vintage.engine.VintageTestEngine", "org.junit.Test", "4.12"),
    TESTNG("testng", "org.junit.support.testng.engine.TestNGTestEngine", "org.testng.TestNG", "6.14.3");

    fun problem(loader: URLClassLoader): String? {
        val nativeName = if (this == JUNIT4) "JUnit 4" else "TestNG"
        try {
            val registered = loader.getResources(TEST_ENGINE_SERVICE).asSequence().any { url ->
                val connection = url.openConnection().apply { useCaches = false }
                connection.getInputStream().bufferedReader().useLines { lines ->
                    lines.any { it.substringBefore('#').trim() == provider }
                }
            }
            val adapter = try {
                loader.versionOf(provider)
            } catch (_: InvalidModuleDescriptorException) {
                return "unknown $nativeName adapter version"
            }
            val supported = if (this == JUNIT4) adapter?.substringBefore('.') in listOf("5", "6") else adapter == "1.0.6"
            if (!registered || !supported) return "$nativeName without a verified '$engine' JUnit Platform engine"
            val version = loader.versionOf(api)
            if (version == null || ModuleDescriptor.Version.parse(version) < ModuleDescriptor.Version.parse(minimum)) {
                return "$nativeName version ${version ?: "unknown"} ('$engine' requires $minimum or newer)"
            }
        } catch (_: IOException) {
            return "unreadable $nativeName test runtime"
        } catch (_: InvalidModuleDescriptorException) {
            return "unknown $nativeName version"
        } catch (_: IllegalArgumentException) {
            return "unknown $nativeName version"
        }
        return null
    }
}

/** 이름을 바꾼 JAR과 클래스패스 순서를 따름. testng-engine은 버전을 모듈 기술자에만 기록함. */
private fun URLClassLoader.versionOf(className: String): String? {
    val resource = getResource(className.replace('.', '/') + ".class") ?: return null
    val connection = resource.openConnection() as? JarURLConnection ?: return null
    connection.useCaches = false
    return connection.jarFile.use { jar ->
        val attributes = jar.manifest?.mainAttributes
        attributes?.getValue("Implementation-Version") ?: attributes?.getValue("Bundle-Version")
            ?: jar.getJarEntry("module-info.class")?.let { entry ->
                jar.getInputStream(entry).use { ModuleDescriptor.read(it).rawVersion().orElse(null) }
            }
    }
}
