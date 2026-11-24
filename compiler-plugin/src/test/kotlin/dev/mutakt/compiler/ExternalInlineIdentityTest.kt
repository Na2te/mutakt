package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * 다른 모듈의 reified inline 함수가 만든 익명 객체(`tag<String>()`)의 JVM 정체가 변이한 빌드에서 일반 빌드와 같은지 봄.
 * 변이 번호가 꺼져 있거나 다른 모듈·같은 모듈의 무관한 번호일 때는 완전한 클래스 이름, 값, 부작용 흔적이 일반 빌드와 같고,
 * 번호 하나를 켜면 그 자리만 고친 소스를 일반 빌드한 것과 같아야 함. `NullReturn`은 외부 inline 피연산자를 한 번만 계산함.
 * `-Xlambdas=indy`와 `class` 둘 다 봄.
 */
class ExternalInlineIdentityTest {
    private val previousCounter = System.getProperty(COUNTER)

    @AfterEach fun reset() {
        activeMutant = NO_MUTANT
        if (previousCounter == null) System.clearProperty(COUNTER) else System.setProperty(COUNTER, previousCounter)
    }

    // 만든 횟수는 시스템 속성에 세어 컴파일한 클래스가 라이브러리 클래스 없이도 읽게 함.
    private val library = """
        package inlinehelper
        inline fun <reified T> tag(): Any = object {
            init { System.setProperty("$COUNTER", ((System.getProperty("$COUNTER") ?: "0").toInt() + 1).toString()) }
            override fun toString(): String = T::class.java.simpleName
        }
    """.trimIndent()

    private val header = """
        import inlinehelper.tag
        enum class E { A, B, C }
        class Holder(@JvmField val key: E)
        val observed = mutableListOf<String>()
        @Suppress("mutakt") fun resetTrace() { observed.clear() }
        @Suppress("mutakt") fun traceText() = observed.joinToString()
        @Suppress("mutakt") fun record(token: Any): Boolean { observed += token.javaClass.name; return token.toString() == "String" }
        @Suppress("mutakt") fun recordedKey(token: Any, key: E): E { record(token); return key }
        @Suppress("mutakt") fun subject(e: E) = e
        @Suppress("mutakt") fun control(): Any = tag<String>()
    """.trimIndent()

    private val direct = "suspend fun direct(): Any? = tag<String>() // @direct"
    private val mixedBody = """
        fun mixedBody(e: E, h: Holder): String = when (val s = subject(e)) {
            h.key -> "field" // @bodyKey
            else -> if (s == E.A && record(tag<String>())) "eq" else "rest" // @bodyHead
        }
    """.trimIndent()
    private val mixedKey = """
        fun mixedKey(e: E, h: Holder): String = when (val s = subject(e)) {
            recordedKey(tag<String>(), h.key) -> "key" // @keyKey
            else -> if (s == E.A) "eq" else "rest" // @keyHead
        }
    """.trimIndent()

    private fun source(direct: String = this.direct, body: String = mixedBody, key: String = mixedKey) =
        listOf(header, direct, body, key).joinToString("\n")

    // 소스의 연산자 하나만 바꾼 같은 함수. 키 비교는 `when`의 키로 쓸 수 없어 같은 순서로 계산하는 주제 없는 `when`으로 씀.
    private fun body(keyOp: String = "==", headOp: String = "==", logic: String = "&&") =
        "fun mixedBody(e: E, h: Holder): String { val s = subject(e); return when { s $keyOp h.key -> \"field\"; " +
            "else -> if (s $headOp E.A $logic record(tag<String>())) \"eq\" else \"rest\" } }"

    private fun key(keyOp: String = "==", headOp: String = "==") =
        "fun mixedKey(e: E, h: Holder): String { val s = subject(e); return when { s $keyOp recordedKey(tag<String>(), h.key) -> \"key\"; " +
            "else -> if (s $headOp E.A) \"eq\" else \"rest\" } }"

    /** 번호가 맡는 자리와 연산자, 그 자리만 고친 소스. */
    private val edits: List<Triple<String, String, String>> = listOf(
        Triple("direct", "NullReturn", source(direct = "suspend fun direct(): Any? { tag<String>(); return null }")),
        Triple("bodyKey", "NegateEquality", source(body = body(keyOp = "!="))),
        Triple("bodyHead", "NegateEquality", source(body = body(headOp = "!="))),
        Triple("bodyHead", "ReplaceLogical", source(body = body(logic = "||"))),
        Triple("keyKey", "NegateEquality", source(key = key(keyOp = "!="))),
        Triple("keyHead", "NegateEquality", source(key = key(headOp = "!="))),
    )

    private fun outputOf(loader: ClassLoader) = File((loader as URLClassLoader).urLs.single().toURI())

    private class Sink : Continuation<Any?> {
        override val context: CoroutineContext = EmptyCoroutineContext
        override fun resumeWith(result: Result<Any?>) = Unit
    }

    /** 완전한 클래스 이름과 값, 외부 inline 피연산자를 계산한 횟수, 부작용 흔적을 한 줄씩 모음. */
    private fun observe(loader: ClassLoader): List<String> {
        fun counted(call: () -> Any?): Pair<Any?, String> {
            System.setProperty(COUNTER, "0")
            return call() to System.getProperty(COUNTER)
        }
        val enumClass = loader.loadClass("E")
        val holder = loader.loadClass("Holder").getConstructor(enumClass).newInstance(enumClass.enumConstants[1])
        val lines = mutableListOf<String>()
        val control = counted { loader.call("control") }
        lines += "control=${control.first?.javaClass?.name} tags=${control.second}"
        val direct = counted { loader.call("direct", Sink()) }
        lines += "direct=${direct.first?.javaClass?.name}|${direct.first} tags=${direct.second}"
        for (constant in enumClass.enumConstants) for (name in listOf("mixedBody", "mixedKey")) {
            loader.call("resetTrace")
            val result = counted { loader.call(name, constant, holder) }
            lines += "$name/$constant=${result.first} tags=${result.second}|${loader.call("traceText")}"
        }
        return lines
    }

    private fun verify(mode: String, dir: File) {
        val arguments = listOf("-Xlambdas=$mode")
        val classpath = listOf(outputOf(compile(library, enabled = false)))
        fun plain(source: String) = compile(source, enabled = false, arguments = arguments, additionalClasspath = classpath)
        val catalog = File(dir, "$mode.tsv")
        val instrumented = compile(source(), catalog, module = ":probe", arguments = arguments, additionalClasspath = classpath)
        val ordinary = observe(plain(source()))
        val lines = source().lines()
        fun lineOf(tag: String) = lines.indexOfFirst { it.trimEnd().endsWith("// @$tag") } + 1

        // 번호를 켜지 않거나 무관한 번호를 켜면 일반 빌드와 완전히 같음. 같은 모듈의 없는 번호도 같음.
        for (id in listOf(NO_MUTANT, ":other#1", ":probe#99999")) {
            activeMutant = id
            assertEquals(ordinary, observe(instrumented), "$mode $id")
        }

        // 목록에 목표 번호 여섯이 모두 남고, 번호마다 그 자리만 고친 소스를 일반 빌드한 것과 같음.
        val mutants = MutantCatalog.read(catalog)
        val expected = edits.map { "${it.first} ${it.second}" }.sorted()
        assertEquals(expected, mutants.map { m -> "${lines[m.line - 1].substringAfterLast("// @")} ${m.operator}" }.sorted(), mode)
        for ((tag, operator, edited) in edits) {
            val id = mutants.single { it.line == lineOf(tag) && it.operator == operator }.id
            activeMutant = id
            val actual = observe(instrumented)
            activeMutant = NO_MUTANT
            assertEquals(observe(plain(edited)), actual, "$mode $id $tag $operator")
        }
    }

    @Test
    fun `an external reified inline object keeps its class name and one evaluation under lambdas as indy`(@TempDir dir: File) = verify("indy", dir)

    @Test
    fun `an external reified inline object keeps its class name and one evaluation under lambdas as class`(@TempDir dir: File) = verify("class", dir)

    private companion object {
        const val COUNTER = "mutakt.inline.tags"
    }
}
