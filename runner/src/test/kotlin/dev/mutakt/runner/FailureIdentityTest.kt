package dev.mutakt.runner

import org.junit.Assume.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.UUID
import java.util.function.IntSupplier

/** 실패시킬 호출의 번호. [FailureIdentityTest]가 띄운 테스트 JVM에만 있음. */
private const val FAILING_PROPERTY = "mutakt.test.failingInvocation"

private fun failing(index: Int) = index == System.getProperty(FAILING_PROPERTY).toInt()

/** 실행마다 다른 표시 이름. 람다 주소처럼 같은 호출도 JVM마다 다르게 보임. */
private fun volatileLabel() = "case ${UUID.randomUUID()}"

@EnabledIfSystemProperty(named = FAILING_PROPERTY, matches = ".+")
class VolatileJupiterNames {
    @TestFactory
    fun dynamic() = (0..1).map { index -> DynamicTest.dynamicTest(volatileLabel()) { check(!failing(index)) } }

    @ParameterizedTest
    @MethodSource("suppliers")
    fun each(supplier: IntSupplier) = check(!failing(supplier.asInt))

    companion object {
        /** 표시 이름이 람다의 `toString`(주소 포함)이 됨. */
        @JvmStatic
        fun suppliers() = listOf(IntSupplier { 0 }, IntSupplier { 1 })
    }
}

/** JUnit 4 `Parameterized`는 매개변수 묶음의 이름이 unique ID에 들어감. */
@RunWith(Parameterized::class)
class VolatileVintageNames(private val index: Int, @Suppress("unused") private val label: String) {
    @org.junit.Test
    fun verify() {
        assumeTrue(System.getProperty(FAILING_PROPERTY) != null)
        check(!failing(index))
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{1}")
        fun data() = (0..1).map { arrayOf<Any>(it, volatileLabel()) }
    }
}

class FailureIdentityTest {
    @Test
    fun `a failure keeps its identity when only its display name changes`(@TempDir dir: File) {
        for (testClass in listOf(VolatileJupiterNames::class.java, VolatileVintageNames::class.java)) {
            val first = failedTests(dir, testClass, failing = 0)
            val repeat = failedTests(dir, testClass, failing = 0)
            assertEquals(first, repeat, "the same failing invocation must compare equal across runs")
            assertTrue(first.none { "case " in it }, first.toString())
        }
    }

    @Test
    fun `a different failing invocation still has a different identity`(@TempDir dir: File) {
        for (testClass in listOf(VolatileJupiterNames::class.java, VolatileVintageNames::class.java)) {
            val first = failedTests(dir, testClass, failing = 0)
            val other = failedTests(dir, testClass, failing = 1)
            assertEquals(first.size, other.size)
            assertTrue(first.intersect(other.toSet()).isEmpty(), "$first and $other must not overlap")
        }
    }

    @Test
    fun `a JUnit 4 Parameterized identity names the parameter set by its position`(@TempDir dir: File) {
        val failure = failedTests(dir, VolatileVintageNames::class.java, failing = 1).single()
        val expected = "[engine:junit-vintage]/[runner:${VolatileVintageNames::class.java.name}]/[test:%5B#1%5D]/" +
            "[test:verify%5B#1%5D(${VolatileVintageNames::class.java.name})]"
        assertEquals(expected, failure)
    }

    private fun failedTests(dir: File, testClass: Class<*>, failing: Int): List<String> {
        val work = File(dir, UUID.randomUUID().toString()).apply { mkdirs() }
        val names = File(work, "names.txt").apply { writeText(testClass.name) }
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            jvmArgs = listOf("-D$FAILING_PROPERTY=$failing"),
            testRunArgs = listOf("--test-class-names-file", names.path),
            workDir = work, rootDir = work,
        )
        val result = tests.run("identity", 60_000)
        assertTrue(result is RunResult.Finished && result.failed > 0, result.toString())
        return (result as RunResult.Finished).failedTests
    }
}
