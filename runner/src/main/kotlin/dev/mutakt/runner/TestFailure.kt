package dev.mutakt.runner

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan
import java.io.File
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/** 표시 이름에 탭·개행이 있어도 결과 파일의 행/열 경계를 깨지 않게 함. */
internal fun escapeField(value: String): String = value.replace("\\", "\\\\")
    .replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")

private val escapedField = Regex("""\\([\\tnr])""")

internal fun unescapeField(value: String): String =
    if ('\\' !in value) value else escapedField.replace(value) {
        when (it.groupValues[1]) { "t" -> "\t"; "n" -> "\n"; "r" -> "\r"; else -> "\\" }
    }

/**
 * halt/시간 초과에는 JUnit 요약이 없으므로 실행 중인 테스트를 별도로 남김.
 *
 * 시작·끝마다 파일을 열어 새로 쓰고 이름을 바꾸면 테스트마다 수 ms가 듦(백신이 있는 Windows에서 동적 테스트 5000개에
 * 30초 넘게). 그래서 파일을 한 번만 열어 두고 매번 앞에서부터 덮어씀. 쓴 내용은 곧바로 OS에 넘어가므로 테스트가
 * `Runtime.halt`를 부르거나 러너가 JVM을 강제로 끝내도 남음. 줄어든 내용 뒤는 빈 줄로 채움. 읽는 쪽([ForkedTests])은
 * JVM이 끝난 뒤 빈 줄을 빼고 읽음.
 */
internal class RunningTests(private val file: File) : TestExecutionListener {
    private val running = linkedMapOf<String, String>()
    private var channel: FileChannel? = null

    private var bytes = ByteArray(0)
    /** Any nonblank bytes from the previous checkpoint lie inside this prefix. */
    private var previousLength = 0

    @Synchronized
    override fun executionStarted(test: TestIdentifier) {
        if (!test.isTest) return
        running[test.uniqueId] = escapeField("${test.uniqueId} ${test.displayName}")
        save()
    }

    @Synchronized
    override fun executionFinished(test: TestIdentifier, result: TestExecutionResult) {
        if (!test.isTest) return
        running.remove(test.uniqueId)
        save()
    }

    private fun save() {
        // 선택적인 진단 때문에 파일 접근을 제한하는 테스트 자체가 실패하지 않게 함. 열지 못했으면 다음 기록 때 다시 염.
        runCatching {
            val output = channel ?: FileChannel.open(file.toPath(), CREATE, WRITE, TRUNCATE_EXISTING).also { channel = it }
            val text = running.values.joinToString("\n").toByteArray(Charsets.UTF_8)
            val length = maxOf(text.size, previousLength)
            if (bytes.size < length) bytes = ByteArray(length)
            text.copyInto(bytes)
            bytes.fill('\n'.code.toByte(), text.size, length)
            val buffer = ByteBuffer.wrap(bytes, 0, length)
            // A short write that throws still leaves this whole prefix to clear at the next checkpoint.
            previousLength = length
            var position = 0L
            while (buffer.hasRemaining()) position += output.write(buffer, position)
            previousLength = text.size
        }
    }
}

/**
 * 반복 실행과 비교할 수 없는 실패 식별자의 머리말. 프레임워크가 실행마다 같은 값을 주지 않아 어느 테스트인지 가릴 수 없는
 * 실패에 붙임. [MutationRunner]는 이런 실패가 있으면 `KILLED`로 확정하지 않음. Gradle 실행 방식의 init script
 * (`mutakt-test.init.gradle`)도 같은 글자를 씀.
 */
internal const val NO_STABLE_IDENTITY = "no stable identity: "

/**
 * 반복 실행끼리 비교할 실패 식별자를 만듦. 표시 이름은 넣지 않음. 람다 주소·난수·시각이 들어간 표시 이름은 실행마다
 * 달라 같은 실패도 다른 실패로 보임. 표시 이름은 표준 출력의 실패 요약에 남음.
 *
 * 식별자는 JUnit Platform의 unique ID임. Jupiter의 매개변수·동적 테스트는 몇 번째인지(`#1`)로 구분해 그대로 씀.
 * Vintage 엔진은 JUnit 4 `Parameterized`의 매개변수 묶음을 그 이름(`[이름]`)으로 구분해, 이 이름만 묶음의 순서
 * (`[#0]`)로 바꿈. 묶음 순서는 `@Parameters`가 돌려준 순서라 Jupiter의 `#1`과 같은 뜻임. Suite 안의 클래스도 같음.
 *
 * TestNG 엔진(testng-engine)은 호출을 시작한 순서(`[invoc:0]`)로 구분함. 호출이 한 스레드에서 차례로 돌면 데이터 행
 * 순서와 같아 그대로 씀. 병렬 DataProvider처럼 여러 스레드에서 돌면 시작 순서가 실행마다 바뀌어 다른 행이 같은 번호를
 * 받음. 그때는 번호 대신 행의 매개변수 값(표시 이름 `[번호] 값`의 `값`, `[row:값]`)으로 구분함. 값이 없거나 그 메서드의
 * 다른 호출과 같으면 행을 가릴 수 없어 [NO_STABLE_IDENTITY]를 붙임. 그 밖의 unique ID는 그대로 씀.
 */
internal class FailureIdentities : TestExecutionListener {
    @Volatile private var plan: TestPlan? = null
    val hasOnlyEngineRoots: Boolean get() = plan?.let { p -> p.roots.all { p.getChildren(it).isEmpty() } } == true
    // Failure IDs are resolved after execution, when the plan contains all dynamically registered children.
    private val vintagePositions = HashMap<TestIdentifier, VintageRowPositions?>()

    /** TestNG 메서드(호출의 부모 unique ID)마다 호출을 시작한 스레드와 행 값의 개수. */
    private val testNgInvocations = ConcurrentHashMap<String, TestNgInvocations>()

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        vintagePositions.clear()
        plan = testPlan
    }

    override fun executionStarted(test: TestIdentifier) {
        if (!test.isTest || !isTestNgInvocation(test)) return
        val method = test.parentId.orElse(null) ?: return
        testNgInvocations.computeIfAbsent(method) { TestNgInvocations() }.add(Thread.currentThread(), rowValues(test.displayName))
    }

    fun of(test: TestIdentifier): String {
        if (!test.uniqueId.startsWith("[engine:junit-vintage]")) return testNgId(test) ?: test.uniqueId
        return plan?.let { runCatching { stableVintageId(test, it, vintagePositions) }.getOrNull() } ?: test.uniqueId
    }

    /** 여러 스레드에서 돈 TestNG 호출이면 행의 값으로 만든 식별자. 아니면 null. */
    private fun testNgId(test: TestIdentifier): String? {
        if (!isTestNgInvocation(test)) return null
        val method = test.parentId.orElse(null) ?: return null
        val invocations = testNgInvocations[method] ?: return null
        if (invocations.threadCount() <= 1) return null
        val row = rowValues(test.displayName)
        if (row == null || invocations.rowCount(row) != 1) return NO_STABLE_IDENTITY + test.uniqueId
        return UniqueId.parse(method).append("row", row).toString()
    }
}

/**
 * 한 TestNG 메서드의 호출 기록. 병렬 호출이 함께 씀.
 *
 * 행 값마다 개수를 호출이 시작할 때 세어 둠. 실패마다 모든 호출을 다시 훑으면 실패 식별자를 만드는 데 호출 수의 제곱이
 * 들어 행 4000개에 수 초가 걸림.
 */
private class TestNgInvocations {
    private val threads = Collections.newSetFromMap(IdentityHashMap<Thread, Boolean>())
    private val rowCounts = HashMap<String, Int>()

    /** [row]는 호출 표시 이름의 행 값([rowValues]). 없으면 null이고 세지 않음. */
    @Synchronized
    fun add(thread: Thread, row: String?) {
        threads += thread
        if (row != null) rowCounts.merge(row, 1, Int::plus)
    }

    @Synchronized
    fun threadCount(): Int = threads.size

    @Synchronized
    fun rowCount(row: String): Int = rowCounts[row] ?: 0
}

/** 테스트마다 부르므로 다른 엔진은 unique ID를 풀지 않고 거름. */
private fun isTestNgInvocation(test: TestIdentifier): Boolean =
    test.uniqueId.startsWith("[engine:testng]") && runCatching { UniqueId.parse(test.uniqueId).segments.last().type == "invoc" }.getOrDefault(false)

private val invocationName = Regex("""^\[\d+] (.+)$""", RegexOption.DOT_MATCHES_ALL)

/** testng-engine의 호출 표시 이름 `[번호] 값1, 값2`에서 값 부분. 값이 없거나 이 모양이 아니면 null. */
private fun rowValues(displayName: String): String? =
    invocationName.find(displayName)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

/** Only visit siblings through the furthest failure. Later or out-of-order failures reuse that prefix. */
private class VintageRowPositions(siblings: Set<TestIdentifier>) {
    private val remaining = siblings.iterator()
    private val seen = HashMap<TestIdentifier, Int>()

    fun indexOf(row: TestIdentifier): Int? {
        seen[row]?.let { return it }
        while (remaining.hasNext()) {
            val sibling = remaining.next()
            val index = seen.size
            seen[sibling] = index
            if (sibling == row) return index
        }
        return null
    }
}

/** A runner that inherits Parameterized's implementation still assigns one child per parameter set. */
private fun Class<*>.usesStandardParameterRows(): Boolean {
    val parameterized = Class.forName("org.junit.runners.Parameterized", false, classLoader)
    if (this == parameterized) return true
    if (!parameterized.isAssignableFrom(this)) return false

    // A subclass can supply its own descriptors or emit different events through a JUnit hook.
    // Additional helper methods do not override those hooks.
    val junitMethods = generateSequence(parameterized) { it.superclass }.takeWhile { it != Any::class.java }
        .flatMap { it.declaredMethods.asSequence() }
        .filter { !Modifier.isPrivate(it.modifiers) && !Modifier.isStatic(it.modifiers) }
        .map { it.name to it.parameterTypes.toList() }.toSet()
    return generateSequence(this) { it.superclass }.takeWhile { it != parameterized }
        .flatMap { it.declaredMethods.asSequence() }
        .none { (it.name to it.parameterTypes.toList()) in junitMethods }
}

/** [test]가 Vintage의 `Parameterized` 묶음 안에 있으면 묶음 이름을 순서로 바꾼 unique ID. 아니면 null. */
private fun stableVintageId(
    test: TestIdentifier,
    plan: TestPlan,
    positions: MutableMap<TestIdentifier, VintageRowPositions?>,
): String? {
    val segments = UniqueId.parse(test.uniqueId).segments
    if (segments.first().type != "engine" || segments.first().value != "junit-vintage") return null
    // 엔진부터 [test]까지. k번째 노드의 unique ID는 segments의 앞 k+1개임.
    val chain = generateSequence(test) { plan.getParent(it).orElse(null) }.toList().asReversed()
    if (chain.size != segments.size || chain.withIndex().any { (k, node) -> UniqueId.parse(node.uniqueId).segments.size != k + 1 }) {
        return null
    }
    val values = segments.map { it.value }.toMutableList()
    var changed = false
    for (k in 2 until segments.size) {
        // `Parameterized`의 묶음은 클래스 바로 아래의 `[이름]`이고, 그 안 테스트 이름은 `메서드[이름](클래스)`임. 클래스는
        // 혼자 돌면 `runner`, Suite 안에서는 `test`임. JVM 메서드 이름에는 `[`가 없어 `[이름]`은 테스트 메서드가 아님.
        val name = segments[k].value
        if (segments[k].type != "test" || segments[k - 1].type !in setOf("runner", "test")) continue
        if (name.length < 2 || !name.startsWith('[') || !name.endsWith(']')) continue
        val parent = chain[k - 1]
        if (parent !in positions) {
            // A custom runner can give real test groups bracketed names and reorder them between launches.
            val source = parent.source.orElse(null) as? ClassSource
            val parameterized = source != null && source.className == segments[k - 1].value &&
                source.getJavaClass().junit4Runner()?.usesStandardParameterRows() == true
            positions[parent] = if (parameterized) VintageRowPositions(plan.getChildren(parent)) else null
        }
        val rows = positions[parent] ?: continue
        val index = rows.indexOf(chain[k]) ?: return null
        val stable = "[#$index]"
        values[k] = stable
        for (j in k + 1 until values.size) values[j] = values[j].replace(name, stable)
        changed = true
    }
    if (!changed) return null
    return (1 until segments.size).fold(UniqueId.forEngine(values[0])) { id, k -> id.append(segments[k].type, values[k]) }.toString()
}
