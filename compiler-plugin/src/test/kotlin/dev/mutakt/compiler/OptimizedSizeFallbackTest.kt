package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.kotlin.backend.jvm.extensions.ClassGenerator
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.MethodTooLargeException
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.JumpInsnNode
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.LookupSwitchInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TableSwitchInsnNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.net.URLEncoder

/**
 * 최적화 전 코드로는 64KB를 넘지만 Kotlin의 최적화 뒤에는 JVM 상한 안인 메서드를 원본 바이트코드로 되돌리지 않는지 봄.
 *
 * `g`에는 인라인 람다 2,042개가 펼쳐짐. 원본 클래스를 넘겨 보호를 켜면 이 생성기가 받는 최적화 전 코드의 상한은 약 15만 바이트지만,
 * 보호 없이 변이한 최종 메서드는 61,407바이트(비교 40개를 더하면 약 64,070바이트)라 그대로 실행됨. 비교 80개를 더한 대조군은 원본은
 * 상한 안이지만 보호 없이 변이하면 `Method too large`로 컴파일이 실패하므로 여전히 되돌려야 함. 람다 `a`는 따로 메서드가 되어 어느 쪽에서도
 * 변이가 살아 있어야 함.
 */
class OptimizedSizeFallbackTest {
    @AfterEach fun reset() { activeMutant = NO_MUTANT }

    private fun source(comparisons: Int) = buildString {
        appendLine("@Suppress(\"mutakt\") fun sink(i: Int): Int = i")
        appendLine("fun g(x: Int): Int {")
        appendLine("    val a = { y: Int -> y > x } // lambda")
        appendLine("    var keep = listOf(1, 2, 3).count(a)")
        repeat(2042) { appendLine("    repeat(1) { sink(100) }") }
        for (i in 1..comparisons) appendLine("    if (x < $i) keep++ // comparison $i")
        appendLine("    return keep // return")
        appendLine("}")
    }

    private fun outputOf(loader: ClassLoader) = File((loader as URLClassLoader).urLs.single().toURI())

    private fun protection(original: ClassLoader) =
        listOf("-P", "plugin:$PLUGIN_ID:original-classes=${URLEncoder.encode(outputOf(original).path, Charsets.UTF_8)}")

    private fun scope(catalog: File) = File(catalog.parentFile, SCOPE_FILE_NAME).readLines().drop(1).map { it.split('\t') }

    private fun lineOf(source: String, marker: String) = source.lines().indexOfFirst { it.endsWith("// $marker") } + 1

    /** `x = 1`에서 `g`의 값. 람다가 센 수에 `1 < i`인 비교 수를 더함. */
    private fun expected(counted: Int, comparisons: Int) = counted + maxOf(comparisons - 1, 0)

    @Test
    fun `a method that fits after Kotlin's optimization keeps its mutants and its bytes`(@TempDir dir: File) {
        for (comparisons in listOf(0, 40)) {
            val source = source(comparisons)
            val original = compile(source, enabled = false)
            val unprotectedCatalog = File(dir, "unprotected-$comparisons/mutants.tsv").apply { parentFile.mkdirs() }
            val unprotected = compile(source, unprotectedCatalog, module = ":app")
            val catalog = File(dir, "protected-$comparisons/mutants.tsv").apply { parentFile.mkdirs() }
            val log = StringBuilder()
            val protected = compile(source, catalog, module = ":app", output = log, arguments = protection(original))

            assertFalse("left unmutated" in log, "$comparisons: $log")
            assertEquals(emptyList<List<String>>(), scope(catalog).filter { it[0] in setOf("bytecode_fallback", "partial", "eliminated", "size_limit") })
            // 되돌리지 않으면 보호는 아무것도 바꾸지 않음: 보호 없이 변이한 클래스와 바이트까지 같고 목록도 같음.
            assertTrue(File(outputOf(unprotected), "SourceKt.class").readBytes()
                .contentEquals(File(outputOf(protected), "SourceKt.class").readBytes()), "$comparisons: same class bytes")
            // 두 빌드는 다른 임시 디렉터리의 소스라 경로만 다름.
            fun sites(file: File) = MutantCatalog.read(file).map { listOf(it.id, it.operator, it.line, it.column) }
            assertEquals(sites(unprotectedCatalog), sites(catalog))

            val mutants = MutantCatalog.read(catalog)
            assertEquals(2 + 2 * comparisons + 1, mutants.size, "$comparisons: $mutants")
            for (id in listOf(NO_MUTANT, ":other#1", ":app#99999")) {
                activeMutant = id
                for (x in listOf(0, 1, 50)) assertEquals(original.call("g", x), protected.call("g", x), "$comparisons $id $x")
            }
            fun result(line: Int, operator: String): Any? {
                activeMutant = mutants.single { it.line == line && it.operator == operator }.id
                return protected.call("g", 1).also { activeMutant = NO_MUTANT }
            }
            val lambda = lineOf(source, "lambda")
            assertEquals(expected(2, comparisons), original.call("g", 1))
            assertEquals(0, result(lineOf(source, "return"), "ZeroReturn"))
            assertEquals(expected(1, comparisons), result(lambda, "NegateComparison"))
            assertEquals(expected(3, comparisons), result(lambda, "ConditionalBoundary"))
            if (comparisons > 0) assertEquals(expected(2, comparisons) + 1, result(lineOf(source, "comparison 1"), "NegateComparison"))
        }
    }

    @Test
    fun `a method that is still too large after optimization is restored and keeps the lambda's mutants`(@TempDir dir: File) {
        val source = source(80)
        val original = compile(source, enabled = false)
        // 보호가 없으면 컴파일러가 이 메서드를 쓰지 못함. 되돌리는 것이 실제로 필요한 대조군임.
        val failure = assertThrows(IllegalStateException::class.java) { compile(source, File(dir, "unprotected.tsv"), module = ":app") }
        assertTrue("Method too large: SourceKt.g (I)I" in failure.message.orEmpty(), failure.message)

        val catalog = File(dir, "protected/mutants.tsv").apply { parentFile.mkdirs() }
        val log = StringBuilder()
        val protected = compile(source, catalog, module = ":app", output = log, arguments = protection(original))
        assertTrue("JVM method SourceKt.g(I)I left unmutated" in log, "$log")
        val fallback = scope(catalog).single { it[0] == "bytecode_fallback" }
        assertEquals("SourceKt.g(I)I", fallback[3])
        assertTrue(fallback[4].endsWith(";removed=161"), fallback[4])
        val restored = scope(catalog).single { it[0] == "skipped_range" && it[3] == fallback[3] }
        assertEquals(lineOf(source, "comparison 1").toString(), restored[2])
        assertEquals("reason=bytecode_fallback;end_line=${lineOf(source, "return")}", restored[4])

        val lambda = lineOf(source, "lambda")
        val mutants = MutantCatalog.read(catalog)
        assertEquals(listOf("ConditionalBoundary", "NegateComparison"), mutants.map { it.operator }.sorted())
        assertTrue(mutants.all { it.line == lambda }, "$mutants")
        for (id in listOf(NO_MUTANT, ":other#1", ":app#99999")) {
            activeMutant = id
            for (x in listOf(0, 1, 50)) assertEquals(original.call("g", x), protected.call("g", x), "$id $x")
        }
        for ((operator, counted) in listOf("NegateComparison" to 1, "ConditionalBoundary" to 3)) {
            activeMutant = mutants.single { it.operator == operator }.id
            assertEquals(expected(counted, 80), protected.call("g", 1), operator)
        }
    }

    @Test
    fun restoredCopiesOfSharedInlineMutantsRemainInTheCatalog(@TempDir dir: File) {
        val source = """
            @Suppress("NOTHING_TO_INLINE") inline fun adjusted(x: Int): Int = x + 1 // shared
            fun small(x: Int): Int = adjusted(x)
        """.trimIndent() + "\n" + source(80).replace(
            "listOf(1, 2, 3).count(a)", "listOf(1, 2, 3).count(a) + adjusted(x)"
        )
        val original = compile(source, enabled = false)
        val catalog = File(dir, "mutants.tsv")
        val protected = compile(source, catalog, module = ":app", arguments = protection(original))
        val records = scope(catalog)
        val fallback = records.single { it[0] == "bytecode_fallback" }
        assertEquals("SourceKt.g(I)I", fallback[3])
        val eliminated = records.filter { it[0] == "eliminated" }.map { it[3] }.toSet()
        assertTrue(eliminated.isNotEmpty())
        assertEquals(eliminated.size, fallback[4].substringAfter(";removed=").toInt())

        val shared = MutantCatalog.read(catalog).filter { it.line == lineOf(source, "shared") }
        assertEquals(setOf("ReplaceArithmetic", "ZeroReturn"), shared.map { it.operator }.toSet())
        val partial = records.filter { it[0] == "partial" }.map { it[3] to it[4] }
        assertEquals(shared.map { it.id to "${fallback[3]};column=${it.column}" }.toSet(), partial.toSet())
        assertEquals(shared.size, partial.size)

        val ordinaryLarge = original.call("g", 4)
        assertEquals(5, protected.call("small", 4))
        assertEquals(ordinaryLarge, protected.call("g", 4))
        for (site in shared) {
            activeMutant = site.id
            assertEquals(if (site.operator == "ReplaceArithmetic") 3 else 0, protected.call("small", 4))
            assertEquals(ordinaryLarge, protected.call("g", 4))
        }
    }

    /** 상수 풀이 작은 새 클래스에 그대로 쓴 길이가 상한 안인지. 실제 클래스의 `ldc`는 이보다 길 수 있음. */
    private fun encodes(method: MethodNode): Boolean {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "Plain", null, "java/lang/Object", null)
        method.instructions.resetLabels()
        method.accept(writer)
        method.instructions.resetLabels()
        writer.visitEnd()
        return try {
            writer.toByteArray()
            true
        } catch (_: MethodTooLargeException) {
            false
        }
    }

    private fun method(build: MethodNode.() -> Unit) =
        MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "m", "()V", null, null).apply {
            build()
            maxStack = 1
        }

    private fun MethodNode.nops(count: Int) = repeat(count) { instructions.add(InsnNode(Opcodes.NOP)) }

    @Test
    fun switchAlignmentCanForceAWideJumpEvenWithAShorterConstantLoad() {
        fun body(tail: Int) = method {
            val next = LabelNode()
            val end = LabelNode()
            instructions.add(LdcInsnNode("value"))
            instructions.add(InsnNode(Opcodes.POP))
            instructions.add(InsnNode(Opcodes.ICONST_0))
            instructions.add(JumpInsnNode(Opcodes.IFEQ, end))
            instructions.add(InsnNode(Opcodes.ICONST_0))
            instructions.add(TableSwitchInsnNode(0, 0, next, next))
            instructions.add(next)
            // The switch ends at byte 28 for either ldc width. The jump starts one byte
            // earlier with ldc, so its distance is 32,768 instead of 32,767 with ldc_w.
            nops(32_772 - 28)
            instructions.add(end)
            nops(tail)
            instructions.add(InsnNode(Opcodes.RETURN))
        }
        val small = body(32_700)
        assertTrue(encodes(small))
        assertTrue(fitsJvmCodeLimit(small))
        val large = body(65_535 - 32_772 - 1)
        assertFalse(encodes(large))
        assertFalse(fitsJvmCodeLimit(large))
    }

    @Test
    fun `the code length bound is exact at the limit and never shorter than a real class`() {
        // 65,535바이트까지 받고 65,536바이트는 받지 않음.
        assertTrue(fitsJvmCodeLimit(method { nops(65_534); instructions.add(InsnNode(Opcodes.RETURN)) }))
        assertFalse(fitsJvmCodeLimit(method { nops(65_535); instructions.add(InsnNode(Opcodes.RETURN)) }))

        // 상수 풀 번호가 255를 넘는 실제 클래스에서는 `ldc`가 3바이트라 2바이트로 재면 안 됨.
        val constants = method {
            repeat(21_000) { instructions.add(LdcInsnNode("s")); instructions.add(InsnNode(Opcodes.POP)) }
            instructions.add(InsnNode(Opcodes.RETURN))
        }
        assertTrue(encodes(constants), "63,001 bytes with a two-byte ldc")
        assertFalse(fitsJvmCodeLimit(constants), "84,001 bytes once every ldc is ldc_w")

        // switch 앞 정렬 바이트는 위치에 따라 0~3바이트임. 실제 길이가 상한인 경우와 하나 넘는 경우를 위치마다 봄.
        for (before in 0..3) for (over in 0..1) {
            val padding = (4 - (before + 1) % 4) % 4
            val switch = method {
                val end = LabelNode()
                nops(before)
                instructions.add(LookupSwitchInsnNode(end, IntArray(0), emptyArray()))
                nops(65_535 + over - (before + 1 + padding + 8 + 1))
                instructions.add(end)
                instructions.add(InsnNode(Opcodes.RETURN))
            }
            assertEquals(over == 0, encodes(switch), "real length with $before bytes before the switch")
            if (fitsJvmCodeLimit(switch)) assertTrue(encodes(switch), "$before $over: the bound is not shorter than the class")
            if (over == 1) assertFalse(fitsJvmCodeLimit(switch), "$before")
        }

        // 32,767바이트를 넘는 앞쪽 분기는 ASM이 goto_w로 늘림. 늘어난 길이로 상한을 넘으면 받지 않음.
        for (over in 0..1) {
            val far = method {
                val end = LabelNode()
                instructions.add(JumpInsnNode(Opcodes.GOTO, end))
                nops(65_535 + over - (5 + 1))
                instructions.add(end)
                instructions.add(InsnNode(Opcodes.RETURN))
            }
            assertEquals(over == 0, encodes(far), "goto_w $over")
            assertEquals(over == 0, fitsJvmCodeLimit(far), "goto_w $over")
        }
    }

    @Test
    fun `a generator below that is not Kotlin's own chain gives no optimized size`() {
        val other = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ClassGenerator::class.java)) { _, _, _ -> null } as ClassGenerator
        assertNull(EmittedCode.below(other))
    }
}
