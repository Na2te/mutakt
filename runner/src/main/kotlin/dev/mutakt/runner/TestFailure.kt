package dev.mutakt.runner

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.UniqueId
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

/** 표시 이름에 탭·개행이 있어도 결과 파일의 행/열 경계를 깨지 않게 함. */
internal fun escapeField(value: String): String = value.replace("\\", "\\\\")
    .replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")

internal fun unescapeField(value: String): String = Regex("""\\([\\tnr])""").replace(value) {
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

    /** 지금까지 쓴 가장 긴 내용의 길이. 그보다 짧게 쓸 때 남는 앞 내용을 빈 줄로 덮음. */
    private var written = 0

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
            val buffer = ByteBuffer.allocate(maxOf(text.size, written)).put(text)
            while (buffer.hasRemaining()) buffer.put('\n'.code.toByte())
            buffer.flip()
            var position = 0L
            while (buffer.hasRemaining()) position += output.write(buffer, position)
            written = maxOf(written, text.size)
        }
    }
}

/**
 * 반복 실행끼리 비교할 실패 식별자를 만듦. 표시 이름은 넣지 않음. 람다 주소·난수·시각이 들어간 표시 이름은 실행마다
 * 달라 같은 실패도 다른 실패로 보임. 표시 이름은 표준 출력의 실패 요약에 남음.
 *
 * 식별자는 JUnit Platform의 unique ID임. Jupiter의 매개변수·동적 테스트는 몇 번째인지(`#1`)로 구분해 그대로 씀.
 * Vintage 엔진은 JUnit 4 `Parameterized`의 매개변수 묶음을 그 이름(`[이름]`)으로 구분해, 이 이름만 묶음의 순서
 * (`[#0]`)로 바꿈. 묶음 순서는 `@Parameters`가 돌려준 순서라 Jupiter의 `#1`과 같은 뜻임. 이 모양이 아닌 unique ID는
 * 그대로 씀.
 */
internal class FailureIdentities : TestExecutionListener {
    @Volatile private var plan: TestPlan? = null

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        plan = testPlan
    }

    fun of(test: TestIdentifier): String =
        plan?.let { runCatching { stableVintageId(test, it) }.getOrNull() } ?: test.uniqueId
}

/** [test]가 Vintage의 `Parameterized` 묶음 안에 있으면 묶음 이름을 순서로 바꾼 unique ID. 아니면 null. */
private fun stableVintageId(test: TestIdentifier, plan: TestPlan): String? {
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
        // `Parameterized`의 묶음은 클래스(runner) 바로 아래의 `[이름]`이고, 그 안 테스트 이름은 `메서드[이름](클래스)`임.
        val name = segments[k].value
        if (segments[k].type != "test" || segments[k - 1].type != "runner") continue
        if (name.length < 2 || !name.startsWith('[') || !name.endsWith(']')) continue
        val index = plan.getChildren(chain[k - 1]).indexOf(chain[k])
        if (index < 0) return null
        val stable = "[#$index]"
        values[k] = stable
        for (j in k + 1 until values.size) values[j] = values[j].replace(name, stable)
        changed = true
    }
    if (!changed) return null
    return (1 until segments.size).fold(UniqueId.forEngine(values[0])) { id, k -> id.append(segments[k].type, values[k]) }.toString()
}
