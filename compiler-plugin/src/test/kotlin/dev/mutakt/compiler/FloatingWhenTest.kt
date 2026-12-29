package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * `Float`·`Double` 대상 `when`의 키 비교 변이를 봄.
 *
 * 켠 ID는 그 키 하나만 정적 타입 그대로 `!=`로 바꾼 Kotlin과 같아야 함. NaN·±0·±무한대의 IEEE 비교, 동적 키를 부른 횟수와 순서,
 * 던지는 키가 도는 시점이 같아야 하고, 널이 든 non-null 대상은 일반 빌드와 같은 시점에 NPE가 나야 함. `Double?`·`Any?` 대상은 박싱
 * 비교의 대조군임.
 */
class FloatingWhenTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    @Test
    fun customEqualityKeepsItsIdentityForFloatingKeys(@TempDir dir: File) {
        val source = """
            fun classify(x: Double) = when (x) {
                0.0 -> "zero"
                else -> "other"
            }
        """.trimIndent()
        // The registrar checks that the catalog contains only the requested custom operator.
        val plugin = testFilePlugin(dir, CustomEqualityOnly::class.java)
        val loader = compile(source, enabled = false, precedingPlugin = plugin)
        assertEquals("zero", loader.call("classify", -0.0))
        assertEquals("other", loader.call("classify", Double.NaN))
        activeMutant = "#0"
        assertEquals("other", loader.call("classify", -0.0))
        assertEquals("zero", loader.call("classify", Double.NaN))
    }

    /** `when ($subject)`의 [keys]. 키마다 분기 하나이고 본문은 `k<번호>`, else는 `D`를 남김. */
    private class Shape(val name: String, val param: String, val subject: String, val keys: List<String>, val control: Boolean = false) {
        fun source() = "fun $name($param): String = when ($subject) { " +
            keys.withIndex().joinToString("; ") { (i, key) -> "$key -> hit(\"k$i\")" } + "; else -> hit(\"D\") }"

        /** [flipped]번째 키 하나만 `!=`로 바꾼 직접 편집본. 대상은 한 번만 계산하고 원래 정적 타입의 값으로 묶음. */
        fun oracle(flipped: Int) = "fun ${name}Flip$flipped($param): String { val s = $subject; return when { " +
            keys.withIndex().joinToString("; ") { (i, key) -> "s ${if (i == flipped) "!=" else "=="} $key -> hit(\"k$i\")" } +
            "; else -> hit(\"D\") } }"
    }

    private val header = """
        val trace = StringBuilder()
        @Suppress("mutakt") fun resetTrace() { trace.clear() }
        @Suppress("mutakt") fun getTraceText() = trace.toString()
        @Suppress("mutakt") fun hit(label: String): String { trace.append(label); return label }
        @Suppress("mutakt", "UNCHECKED_CAST") fun <T> hole(): T = null as T
        @Suppress("mutakt") fun subD(d: Double): Double { trace.append("S"); return d }
        @Suppress("mutakt") fun subF(f: Float): Float { trace.append("S"); return f }
        @Suppress("mutakt") fun subDN(d: Double?): Double? { trace.append("S"); return d }
        @Suppress("mutakt") fun subA(a: Any?): Any? { trace.append("S"); return a }
        @Suppress("mutakt") fun key(d: Double): Double { trace.append("K"); return d }
        @Suppress("mutakt") fun keyF(f: Float): Float { trace.append("K"); return f }
        @Suppress("mutakt") fun boom(): Double { trace.append("X"); throw IllegalStateException("key") }
    """.trimIndent()

    private val doubles = listOf(Double.NaN, 0.0, -0.0, 1.5, 2.5, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
    private val floats = listOf(Float.NaN, 0.0f, -0.0f, 1.5f, 2.5f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)

    @Test
    fun `floating keys match one-key edits and a null receiver fails where the regular build fails`(@TempDir dir: File) {
        val inf = "Double.POSITIVE_INFINITY"
        val shapes = listOf(
            Shape("doubles", "p: Double", "subD(p)", listOf("1.5", "0.0", "Double.NaN", inf, "Double.NEGATIVE_INFINITY")),
            Shape("floats", "p: Float", "subF(p)", listOf("1.5f", "0.0f", "Float.NaN", "Float.NEGATIVE_INFINITY")),
            // 키 평가의 횟수와 순서: 리터럴과 부작용이 있는 동적 키를 섞고, 던지는 키는 앞 분기가 맞으면 평가하지 않음.
            Shape("dynamic", "p: Double", "subD(p)", listOf("key(1.5)", "2.5", "key(0.0)")),
            Shape("throwing", "p: Double", "subD(p)", listOf("1.5", "boom()", "2.5")),
            // 널일 수 있는 입력이 `!!`로 non-null이 되는 경우. 널이면 키를 평가하기 전에 NPE가 남.
            Shape("bang", "p: Double?", "p!!", listOf("key(1.5)", "0.0")),
            // 대조군: 박싱 비교인 `Double?`·`Any?`는 NaN이 같고 0.0과 -0.0이 다름. 키가 몇 개 변이되는지는 따지지 않음.
            Shape("nullableControl", "p: Double?", "subDN(p)", listOf("1.5", "0.0", "Double.NaN", "null"), control = true),
            Shape("anyControl", "p: Any?", "subA(p)", listOf("1.5", "0.0", "Double.NaN", "null"), control = true),
        )
        // 널이 든 non-null 대상: Java `@NotNull`이 거짓인 값과 제네릭으로 만든 널. 키가 동적이어서 NPE 시점이 평가 횟수로 드러남.
        val forged = listOf(
            Shape("forgedJavaDouble", "", "dev.mutakt.compiler.JavaNumbers.lyingNotNullDouble()", listOf("key(1.5)", "0.0")),
            Shape("forgedJavaFloat", "", "dev.mutakt.compiler.JavaNumbers.lyingNotNullFloat()", listOf("keyF(1.5f)", "0.0f")),
            Shape("forgedGeneric", "", "hole<Double>()", listOf("key(1.5)", "0.0")),
        )
        val inputs: Map<String, List<List<Any?>>> = mapOf(
            "doubles" to doubles.map { listOf(it) }, "dynamic" to doubles.map { listOf(it) }, "throwing" to doubles.map { listOf(it) },
            "floats" to floats.map { listOf(it) },
            "bang" to (doubles + null).map { listOf(it) }, "nullableControl" to (doubles + null).map { listOf(it) },
            "anyControl" to (doubles + floats + listOf(null, "x")).map { listOf(it) },
        ).withDefault { listOf(emptyList()) }

        val source = header + "\n" + (shapes + forged).joinToString("\n") { it.source() }
        val oracle = source + "\n" + shapes.flatMap { s -> s.keys.indices.map { s.oracle(it) } }.joinToString("\n")
        val regular = compile(oracle, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(source, catalog)
        val mutants = MutantCatalog.read(catalog)
        val lines = source.lines()
        fun sitesOf(shape: Shape): List<Mutant> {
            val line = lines.indexOfFirst { it.startsWith("fun ${shape.name}(") } + 1
            return mutants.filter { it.line == line }.sortedBy { it.column }
        }
        // 키의 열: 소스에서 키가 시작하는 자리.
        fun columnsOf(shape: Shape): List<Int> {
            val line = lines.single { it.startsWith("fun ${shape.name}(") }
            var from = line.indexOf("when (") + "when (".length + shape.subject.length
            return shape.keys.map { key -> line.indexOf("$key ->", from).also { from = it + key.length } + 1 }
        }

        // non-null 대상은 키마다 NegateEquality 하나임. 대조군은 변이한 키가 어느 것이든 소스의 키 위치여야 함.
        for (shape in (shapes.filterNot { it.control }) + forged) {
            assertEquals(List(shape.keys.size) { "NegateEquality" }, sitesOf(shape).map { it.operator }, shape.name)
            assertEquals(columnsOf(shape), sitesOf(shape).map { it.column }, shape.name)
        }
        for (shape in shapes.filter { it.control }) assertEquals(true, columnsOf(shape).containsAll(sitesOf(shape).map { it.column }), shape.name)

        // 모든 ID를 끄거나 무관한 ID를 켜면 일반 빌드와 같음: NaN·±0·±무한대의 값, 키 평가 흔적과 던진 예외.
        for (id in listOf(NO_MUTANT, ":other#1")) {
            activeMutant = id
            for (shape in shapes + forged) {
                for (args in inputs.getValue(shape.name)) {
                    assertEquals(observe(regular, shape.name, args), observe(instrumented, shape.name, args), "${shape.name} $id $args")
                }
            }
        }
        // 켠 ID는 그 키 하나만 정적 타입 그대로 `!=`로 바꾼 Kotlin과 같음. 대상은 키보다 먼저 한 번 평가됨.
        for (shape in shapes) {
            val columns = columnsOf(shape)
            for (site in sitesOf(shape)) {
                activeMutant = site.id
                val flipped = columns.indexOf(site.column)
                for (args in inputs.getValue(shape.name)) {
                    assertEquals(
                        observe(regular, "${shape.name}Flip$flipped", args), observe(instrumented, shape.name, args),
                        "${shape.name} key $flipped $args",
                    )
                }
            }
        }
        // 키가 던지면 앞 분기가 맞는 값은 던지지 않고, 맞지 않는 값은 `S`(대상) 다음 `X`에서 던짐. 앞 키를 뒤집으면 순서가 바뀜.
        activeMutant = NO_MUTANT
        assertEquals("k0" to "Sk0", observe(instrumented, "throwing", listOf(1.5)))
        assertEquals("java.lang.IllegalStateException" to "SX", observe(instrumented, "throwing", listOf(2.0)))
        // 동적 키는 앞에서부터 하나씩만 평가함: 1.5는 첫 키, 2.5는 리터럴이라 `K` 하나, 0.0은 `K` 둘.
        assertEquals("k0" to "SKk0", observe(instrumented, "dynamic", listOf(1.5)))
        assertEquals("k1" to "SKk1", observe(instrumented, "dynamic", listOf(2.5)))
        assertEquals("k2" to "SKKk2", observe(instrumented, "dynamic", listOf(0.0)))
        assertEquals("k2" to "SKKk2", observe(instrumented, "dynamic", listOf(-0.0)))
        assertEquals("D" to "SKKD", observe(instrumented, "dynamic", listOf(Double.NaN)))

        // 널이 든 non-null 대상은 일반 빌드와 같은 시점에 NPE가 남. 켠 변이도 같은 값·흔적이어야 하므로 직접 편집본이 아니라
        // 일반 빌드와 비교함: 대상을 정적 타입의 원시값으로 먼저 풀어 놓고 키를 평가하므로 키 평가 횟수도 같음.
        for (shape in forged) {
            val plain = observe(regular, shape.name, emptyList())
            assertEquals("java.lang.NullPointerException", plain.first, shape.name)
            for (site in sitesOf(shape)) {
                activeMutant = site.id
                assertEquals(plain, observe(instrumented, shape.name, emptyList()), "${shape.name} ${site.id}")
            }
        }
        activeMutant = NO_MUTANT
        // `!!`로 non-null이 된 널도 같음. 키는 한 번도 평가되지 않음.
        assertEquals("java.lang.NullPointerException" to "", observe(instrumented, "bang", listOf(null)))
        for (site in sitesOf(shapes.single { it.name == "bang" })) {
            activeMutant = site.id
            assertEquals("java.lang.NullPointerException" to "", observe(instrumented, "bang", listOf(null)))
        }
    }

    private fun observe(loader: ClassLoader, name: String, args: List<Any?>): Pair<Any?, Any?> {
        loader.call("resetTrace")
        val result = try { loader.call(name, *args.toTypedArray()) } catch (ex: InvocationTargetException) { ex.targetException.javaClass.name }
        return result to loader.call("getTraceText")
    }
}
