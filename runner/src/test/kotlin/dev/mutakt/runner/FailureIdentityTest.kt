package dev.mutakt.runner

import org.junit.Assume.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestSource
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.engine.support.descriptor.EngineDescriptor
import org.junit.platform.launcher.EngineFilter
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runner.Runner
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunNotifier
import org.junit.runners.Parameterized
import org.junit.runners.Suite
import org.testng.annotations.BeforeMethod
import org.testng.annotations.DataProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
open class VolatileVintageNames(private val index: Int, @Suppress("unused") private val label: String) {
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

/** Suite 안의 JUnit 4 `Parameterized`. Vintage는 Suite 안의 클래스를 `runner`가 아니라 `test`로 둠. */
@RunWith(Suite::class)
@Suite.SuiteClasses(VolatileVintageNames::class)
class VolatileVintageSuite

@RunWith(NamedVintageGroupRunner::class)
class NamedVintageGroups

class InheritedVintageNames(index: Int, label: String) : VolatileVintageNames(index, label)

class DelegatingParameterRunner(type: Class<*>) : Parameterized(type) {
    // ParentRunner.validate() is private. Sharing its name does not override a JUnit hook.
    fun validate() = Unit
}

@RunWith(DelegatingParameterRunner::class)
class DelegatingVintageNames(index: Int, label: String) : VolatileVintageNames(index, label)

class CustomGroupParameterRunner(type: Class<*>) : Parameterized(type) {
    private val groups = NamedVintageGroupRunner(type)
    override fun getDescription(): Description = groups.description
    override fun run(notifier: RunNotifier) = groups.run(notifier)
}

@RunWith(CustomGroupParameterRunner::class)
class CustomParameterGroups(index: Int, label: String) : VolatileVintageNames(index, label)

class NamedVintageGroupRunner(type: Class<*>) : Runner() {
    private val root = Description.createSuiteDescription(type)
    private val failingGroup = System.getProperty("mutakt.test.failingGroup")

    init {
        val groups = listOf("Alpha", "Beta")
        for (name in if (java.lang.Boolean.getBoolean("mutakt.test.reverseGroups")) groups.asReversed() else groups) {
            val group = Description.createSuiteDescription("[$name]")
            group.addChild(Description.createTestDescription(type.name, "verify", "$name/verify"))
            root.addChild(group)
        }
    }

    override fun getDescription(): Description = root

    override fun run(notifier: RunNotifier) {
        for (group in root.children) {
            val failing = group.displayName == "[$failingGroup]"
            notifier.fireTestSuiteStarted(group)
            if (failing && java.lang.Boolean.getBoolean("mutakt.test.failGroupSetup")) {
                notifier.fireTestFailure(Failure(group, AssertionError("group setup failed")))
            } else {
                val test = group.children.single()
                notifier.fireTestStarted(test)
                if (failing) notifier.fireTestFailure(Failure(test, AssertionError("test failed")))
                notifier.fireTestFinished(test)
            }
            notifier.fireTestSuiteFinished(group)
        }
    }
}

/** 먼저 시작할 TestNG 행. */
private const val FIRST_ROW_PROPERTY = "mutakt.test.firstRow"

/** 실패시킬 TestNG 행. */
private const val FAILING_ROW_PROPERTY = "mutakt.test.failingRow"

/** 쉼표로 이은 TestNG 행의 값. */
private const val ROWS_PROPERTY = "mutakt.test.rows"

private fun testNgRows(): Array<Array<Any>> = System.getProperty(ROWS_PROPERTY).split(',').map { arrayOf<Any>(it) }.toTypedArray()

/**
 * 병렬 DataProvider. testng-engine은 호출을 시작한 순서로 `[invoc:N]`을 매김. [FIRST_ROW_PROPERTY]의 행이 먼저 시작하도록
 * 다른 행은 `@BeforeMethod`에서 기다림(testng-engine은 `@BeforeMethod` 뒤에 호출의 시작을 알림).
 */
class ParallelTestNgRows {
    @DataProvider(name = "rows", parallel = true)
    fun rows() = testNgRows()

    @BeforeMethod
    fun order(row: Array<Any>) {
        if (row[0] != System.getProperty(FIRST_ROW_PROPERTY)) check(started.await(30, TimeUnit.SECONDS)) { "the first row did not start" }
    }

    @org.testng.annotations.Test(dataProvider = "rows")
    fun exercise(row: String) {
        if (row == System.getProperty(FIRST_ROW_PROPERTY)) started.countDown()
        check(row != System.getProperty(FAILING_ROW_PROPERTY)) { row }
    }

    companion object {
        val started = CountDownLatch(1)
    }
}

/** 한 스레드에서 차례로 도는 DataProvider. 시작 순서가 곧 행 순서라 `[invoc:N]`을 그대로 씀. */
class SequentialTestNgRows {
    @DataProvider(name = "rows")
    fun rows() = testNgRows()

    @org.testng.annotations.Test(dataProvider = "rows")
    fun exercise(row: String) = check(row != System.getProperty(FAILING_ROW_PROPERTY)) { row }
}

/** testng-engine의 메서드·호출 노드 대역. 테스트 JVM을 띄우지 않고 [FailureIdentities]를 부를 때 씀. */
private class TestNgDescriptor(id: UniqueId, name: String) : AbstractTestDescriptor(id, name) {
    override fun getType() = if (uniqueId.segments.last().type == "invoc") TestDescriptor.Type.TEST else TestDescriptor.Type.CONTAINER
}

class FailureIdentityTest {
    @Test
    fun `a failure keeps its identity when only its display name changes`(@TempDir dir: File) {
        for (testClass in listOf(VolatileJupiterNames::class.java, VolatileVintageNames::class.java, VolatileVintageSuite::class.java)) {
            val first = failedTests(dir, testClass, failing = 0)
            val repeat = failedTests(dir, testClass, failing = 0)
            assertEquals(first, repeat, "the same failing invocation must compare equal across runs")
            assertTrue(first.none { "case " in it }, first.toString())
        }
    }

    @Test
    fun `a different failing invocation still has a different identity`(@TempDir dir: File) {
        for (testClass in listOf(VolatileJupiterNames::class.java, VolatileVintageNames::class.java, VolatileVintageSuite::class.java)) {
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

    @Test
    fun `a JUnit 4 Parameterized class inside a suite also names the parameter set by its position`(@TempDir dir: File) {
        val failure = failedTests(dir, VolatileVintageSuite::class.java, failing = 1).single()
        val name = VolatileVintageNames::class.java.name
        assertTrue(failure.startsWith("[engine:junit-vintage]/[runner:${VolatileVintageSuite::class.java.name}]/"), failure)
        assertTrue(failure.endsWith("/[test:%5B#1%5D]/[test:verify%5B#1%5D($name)]"), failure)
    }

    @Test
    fun `inherited Parameterized runners keep row positions while custom descriptions keep their group names`(@TempDir dir: File) {
        for (owner in listOf(InheritedVintageNames::class.java, DelegatingVintageNames::class.java)) {
            val runner = UniqueId.forEngine("junit-vintage").append("runner", owner.name)
            val expected = runner.append("test", "[#1]").append("test", "verify[#1](${owner.name})")
            assertEquals(listOf(expected.toString()), failedTests(dir, owner, failing = 1))
        }
        val owner = CustomParameterGroups::class.java
        val expected = UniqueId.forEngine("junit-vintage").append("runner", owner.name).append("test", "[Alpha]")
        val actual = failedTests(dir, owner, "mutakt.test.failingGroup" to "Alpha",
            "mutakt.test.reverseGroups" to "true", "mutakt.test.failGroupSetup" to "true")
        assertEquals(listOf(expected.toString()), actual)
    }

    private fun TestDescriptor.child(kind: String, label: String, descriptorType: TestDescriptor.Type, source: TestSource? = null): TestDescriptor =
        object : AbstractTestDescriptor(uniqueId.append(kind, label), label, source) {
            override fun getType() = descriptorType
        }.also(::addChild)

    private fun vintageIdentities(engine: EngineDescriptor): FailureIdentities {
        val request = LauncherDiscoveryRequestBuilder.request().filters(EngineFilter.includeEngines("junit-vintage")).build()
        val plan = TestPlan.from(true, listOf(engine), request.configurationParameters, request.outputDirectoryCreator)
        return FailureIdentities().apply { testPlanExecutionStarted(plan) }
    }

    @Test
    fun `a discovered container distinguishes an empty suite from an engine with no candidates`() {
        val engine = EngineDescriptor(UniqueId.forEngine("junit-vintage"), "Vintage")
        assertTrue(vintageIdentities(engine).hasOnlyEngineRoots)
        engine.child("runner", "EmptySuite", TestDescriptor.Type.CONTAINER)
        assertFalse(vintageIdentities(engine).hasOnlyEngineRoots)
    }

    @Test
    fun onlyRunnersInheritingTheDefaultParameterRowsUseTheirPosition() {
        for ((owner, positional) in listOf(
            VolatileVintageNames::class.java to true,
            InheritedVintageNames::class.java to true,
            DelegatingVintageNames::class.java to true,
            CustomParameterGroups::class.java to false,
            NamedVintageGroups::class.java to false,
        )) {
            val engine = EngineDescriptor(UniqueId.forEngine("junit-vintage"), "Vintage")
            val runner = engine.child("runner", owner.name, TestDescriptor.Type.CONTAINER, ClassSource.from(owner))
            runner.child("test", "[first]", TestDescriptor.Type.CONTAINER)
            val row = runner.child("test", "[second]", TestDescriptor.Type.CONTAINER)
            val test = row.child("test", "verify[second]", TestDescriptor.Type.TEST)
            val identities = vintageIdentities(engine)
            val label = if (positional) "[#1]" else "[second]"
            val expected = runner.uniqueId.append("test", label)
            assertEquals(expected.toString(), identities.of(TestIdentifier.from(row)), owner.name)
            assertEquals(expected.append("test", "verify$label").toString(), identities.of(TestIdentifier.from(test)), owner.name)
        }
    }

    @Test
    fun `a Vintage row missing from the plan keeps its original identity`() {
        val owner = VolatileVintageNames::class.java
        val engine = EngineDescriptor(UniqueId.forEngine("junit-vintage"), "Vintage")
        val runner = engine.child("runner", owner.name, TestDescriptor.Type.CONTAINER, ClassSource.from(owner))
        val known = runner.child("test", "[known]", TestDescriptor.Type.CONTAINER)
        val identities = vintageIdentities(engine)

        // The failure refers to a row outside the plan captured above.
        val missing = runner.child("test", "[missing]", TestDescriptor.Type.CONTAINER)
        assertEquals(missing.uniqueId.toString(), identities.of(TestIdentifier.from(missing)))
        assertEquals(runner.uniqueId.append("test", "[#0]").toString(), identities.of(TestIdentifier.from(known)))
    }

    @Test
    fun `a bracketed group keeps its name without a matching Parameterized class source`() {
        val engine = EngineDescriptor(UniqueId.forEngine("junit-vintage"), "Vintage")
        val rows = VolatileVintageNames::class.java
        val ordinary = FailureIdentityTest::class.java
        val tests = listOf(
            rows.name to null,
            "suite" to ClassSource.from(rows),
            ordinary.name to ClassSource.from(ordinary),
        ).map { (label, source) ->
            engine.child("runner", label, TestDescriptor.Type.CONTAINER, source)
                .child("test", "[named]", TestDescriptor.Type.CONTAINER)
                .child("test", "verify[named]", TestDescriptor.Type.TEST)
        }
        val identities = vintageIdentities(engine)
        for (test in tests) assertEquals(test.uniqueId.toString(), identities.of(TestIdentifier.from(test)))
    }

    @Test
    fun `bracketed names outside a Vintage runner and test path keep their original identity`() {
        val owner = VolatileVintageNames::class.java
        val engine = EngineDescriptor(UniqueId.forEngine("junit-vintage"), "Vintage")
        val tests = listOf("runner" to "group", "suite" to "test").map { (parent, child) ->
            engine.child(parent, owner.name, TestDescriptor.Type.CONTAINER, ClassSource.from(owner))
                .child(child, "[named]", TestDescriptor.Type.CONTAINER)
                .child("test", "verify[named]", TestDescriptor.Type.TEST)
        }
        val identities = vintageIdentities(engine)
        for (test in tests) assertEquals(test.uniqueId.toString(), identities.of(TestIdentifier.from(test)))
    }

    @Test
    fun `a Vintage descriptor with an extra group segment cannot supply a parameter position`() {
        val owner = VolatileVintageNames::class.java
        val engine = EngineDescriptor(UniqueId.forEngine("junit-vintage"), "Vintage")
        val runner = engine.child("runner", owner.name, TestDescriptor.Type.CONTAINER, ClassSource.from(owner))
        // The leaf looks like a standard row, but its actual parent has its own group ID.
        val row = runner.uniqueId.append("test", "[named]")
        val group = object : AbstractTestDescriptor(row.append("group", "custom"), "custom") {
            override fun getType() = TestDescriptor.Type.CONTAINER
        }
        val test = object : AbstractTestDescriptor(row.append("test", "verify[named]"), "verify") {
            override fun getType() = TestDescriptor.Type.TEST
        }
        runner.addChild(group)
        group.addChild(test)
        val identities = vintageIdentities(engine)
        assertEquals(test.uniqueId.toString(), identities.of(TestIdentifier.from(test)))
    }

    @Test
    fun `only complete brackets identify a Vintage parameter row`() {
        val owner = VolatileVintageNames::class.java
        val engine = EngineDescriptor(UniqueId.forEngine("junit-vintage"), "Vintage")
        val runner = engine.child("runner", owner.name, TestDescriptor.Type.CONTAINER, ClassSource.from(owner))
        val labels = listOf("closing]", "[opening", "[]", "[named]", "plain")
        val tests = labels.map { label ->
            runner.child("test", label, TestDescriptor.Type.CONTAINER).child("test", "verify(Rows)", TestDescriptor.Type.TEST)
        }
        val identities = vintageIdentities(engine)
        val expected = listOf("closing]", "[opening", "[#2]", "[#3]", "plain").map { label ->
            runner.uniqueId.append("test", label).append("test", "verify(Rows)").toString()
        }
        assertEquals(expected, tests.map { identities.of(TestIdentifier.from(it)) })
    }

    @Test
    fun `custom Vintage groups retain their failure identities when execution order changes`(@TempDir dir: File) {
        val owner = NamedVintageGroups::class.java
        val runner = UniqueId.forEngine("junit-vintage").append("runner", owner.name)
        for (setup in listOf(false, true)) {
            for ((name, reversed) in listOf("Alpha" to false, "Alpha" to true, "Beta" to true)) {
                val group = runner.append("test", "[$name]")
                val expected = if (setup) group else group.append("test", "$name/verify")
                val actual = failedTests(dir, owner, "mutakt.test.failingGroup" to name,
                    "mutakt.test.reverseGroups" to reversed.toString(), "mutakt.test.failGroupSetup" to setup.toString())
                assertEquals(listOf(expected.toString()), actual)
            }
        }
    }

    @Test
    fun `all failing Vintage rows share one sibling lookup per parameterized runner and plan`() {
        val request = LauncherDiscoveryRequestBuilder.request().selectors(selectClass(VolatileVintageNames::class.java))
            .filters(EngineFilter.includeEngines("junit-vintage")).build()
        val discovered = LauncherFactory.create().discover(request)
        val runner = discovered.getChildren(discovered.roots.single()).single()
        val tests = discovered.getChildren(runner).map { row -> discovered.getChildren(row).single() }
        assertEquals(2, tests.size)
        var lookups = 0
        var visited = 0
        val plan = object : TestPlan(true, discovered.configurationParameters, discovered.outputDirectoryCreator) {
            override fun getParent(test: TestIdentifier) = discovered.getParent(test)
            override fun getChildren(parent: TestIdentifier): Set<TestIdentifier> {
                lookups++
                val siblings = discovered.getChildren(parent)
                return object : Set<TestIdentifier> by siblings {
                    override fun iterator() = siblings.asSequence().onEach { visited++ }.iterator()
                }
            }
        }
        val identities = FailureIdentities()
        repeat(2) { run ->
            identities.testPlanExecutionStarted(plan)
            val first = identities.of(tests.first())
            assertEquals(run * 2 + 1, visited, "a single early failure should not read the rest of the plan")
            val second = identities.of(tests.last())
            assertNotEquals(first, second)
            assertEquals(first, identities.of(tests.first()), "out-of-order failures reuse the visited prefix")
            assertEquals((run + 1) * 2, visited)
            assertEquals(run + 1, lookups)
        }
    }

    @Test
    fun `parallel TestNG rows are told apart by their values, not by the order they started`(@TempDir dir: File) {
        fun failure(first: String, failing: String) =
            failedTests(dir, ParallelTestNgRows::class.java, ROWS_PROPERTY to "Alpha,Beta", FIRST_ROW_PROPERTY to first, FAILING_ROW_PROPERTY to failing)
        val alpha = failure(first = "Alpha", failing = "Alpha")
        // 시작 순서로는 둘 다 `[invoc:0]`임.
        val beta = failure(first = "Beta", failing = "Beta")
        val alphaStartedSecond = failure(first = "Beta", failing = "Alpha")
        assertTrue(alpha.single().endsWith("/[row:Alpha]"), alpha.toString())
        assertNotEquals(alpha, beta)
        assertEquals(alpha, alphaStartedSecond)
    }

    @Test
    fun `parallel TestNG rows with the same values have no stable identity`(@TempDir dir: File) {
        val failures = failedTests(dir, ParallelTestNgRows::class.java, ROWS_PROPERTY to "Same,Same", FIRST_ROW_PROPERTY to "Same", FAILING_ROW_PROPERTY to "Same")
        assertEquals(2, failures.size, failures.toString())
        assertTrue(failures.all { it.startsWith("no stable identity: ") && "[invoc:" in it }, failures.toString())
    }

    @Test
    fun `sequential TestNG rows keep the invocation number`(@TempDir dir: File) {
        val failure = failedTests(dir, SequentialTestNgRows::class.java, ROWS_PROPERTY to "Alpha,Beta", FAILING_ROW_PROPERTY to "Beta").single()
        assertTrue(failure.startsWith("[engine:testng]/") && failure.endsWith("/[invoc:1]"), failure)
    }

    @Test
    fun `repeated TestNG values lose their identity only across worker threads`() {
        val method = UniqueId.forEngine("testng").append("class", "Rows").append("method", "check()")
        val parent = TestNgDescriptor(method, "check")
        fun row(index: Int) = TestIdentifier.from(
            TestNgDescriptor(method.append("invoc", "$index"), "[$index] same").also(parent::addChild),
        )
        val first = row(0)
        val second = row(1)
        val sequential = FailureIdentities()
        sequential.executionStarted(first)
        sequential.executionStarted(second)
        assertEquals(first.uniqueId, sequential.of(first))
        assertEquals(second.uniqueId, sequential.of(second))

        val parallel = FailureIdentities()
        parallel.executionStarted(first)
        Thread { parallel.executionStarted(second) }.apply { start() }.join()
        assertEquals(NO_STABLE_IDENTITY + first.uniqueId, parallel.of(first))
        assertEquals(NO_STABLE_IDENTITY + second.uniqueId, parallel.of(second))
    }

    @Test
    fun `only TestNG invocation nodes derive their identity from parallel row values`() {
        for ((engine, segment) in listOf("other" to "invoc", "testng" to "method")) {
            val parent = TestNgDescriptor(UniqueId.forEngine(engine).append("class", "Rows"), "Rows")
            val identities = FailureIdentities()
            val tests = (0..1).map { index ->
                val node = parent.child(segment, "[$index] case-$index", TestDescriptor.Type.TEST)
                TestIdentifier.from(node)
            }
            for (test in tests) Thread { identities.executionStarted(test) }.apply { start() }.join()
            for (test in tests) assertEquals(test.uniqueId, identities.of(test))
        }
    }

    @Test
    fun `a TestNG sibling on another thread cannot turn a single invocation into a parallel row`() {
        val method = UniqueId.forEngine("testng").append("class", "Rows").append("method", "check()")
        for ((kind, type) in listOf("invoc" to TestDescriptor.Type.CONTAINER, "setup" to TestDescriptor.Type.TEST)) {
            val parent = TestNgDescriptor(method, "check")
            val row = TestIdentifier.from(parent.child("invoc", "[0] data", TestDescriptor.Type.TEST))
            val sibling = TestIdentifier.from(parent.child(kind, "[1] data", type))
            val identities = FailureIdentities()
            identities.executionStarted(row)
            Thread { identities.executionStarted(sibling) }.apply { start() }.join()
            assertEquals(row.uniqueId, identities.of(row), kind)
        }
    }

    @Test
    fun `identities of many parallel TestNG rows take time linear in the rows`() {
        val rows = 10_000
        val method = UniqueId.forEngine("testng").append("class", "Rows").append("method", "check()")
        val parent = TestNgDescriptor(method, "check")
        val invocations = (0 until rows).map { index ->
            TestIdentifier.from(TestNgDescriptor(method.append("invoc", "$index"), "[$index] case-$index").also(parent::addChild))
        }
        val identities = FailureIdentities()
        // 행을 두 스레드에 번갈아 나눠 시작함. 병렬 DataProvider처럼 행의 값으로 식별자를 만들게 됨.
        for (worker in 0..1) {
            Thread { for (index in worker until rows step 2) identities.executionStarted(invocations[index]) }.apply { start() }.join()
        }
        val start = System.nanoTime()
        val ids = invocations.map(identities::of)
        val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertEquals((0 until rows).map { method.append("row", "case-$it").toString() }, ids)
        // 실패마다 모든 호출을 다시 훑던 때는 행 4,000개에 5초, 10,000개에 30초쯤 걸렸음. 이제 수십 ms임.
        assertTrue(millis < 3_000, "identities of $rows parallel rows took $millis ms")
    }

    @Test
    fun `the Gradle init script marks a failure without a stable identity like the runner`() {
        val script = FailureIdentities::class.java.getResource("/mutakt-test.init.gradle")!!.readText()
        assertTrue("def noStableIdentity = '$NO_STABLE_IDENTITY'" in script)
    }

    private fun failedTests(dir: File, testClass: Class<*>, failing: Int): List<String> =
        failedTests(dir, testClass, FAILING_PROPERTY to failing.toString())

    private fun failedTests(dir: File, testClass: Class<*>, vararg properties: Pair<String, String>): List<String> {
        val work = File(dir, UUID.randomUUID().toString()).apply { mkdirs() }
        val names = File(work, "names.txt").apply { writeText(testClass.name) }
        val tests = runnerFixtureProcess(
            workDir = work,
            jvmArgs = properties.map { (name, value) -> "-D$name=$value" },
            testRunArgs = listOf("--test-class-names-file", names.path),
        )
        val result = tests.run("identity", 60_000)
        assertTrue(result is RunResult.Finished && result.failed > 0, result.toString())
        return (result as RunResult.Finished).failedTests
    }
}
