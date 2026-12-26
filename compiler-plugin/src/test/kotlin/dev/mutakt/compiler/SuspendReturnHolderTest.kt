package dev.mutakt.compiler

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.FieldVisitor
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.util.concurrent.CancellationException
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** 컴파일한 소스가 부르는 끝 호출. 받은 Continuation과 호출 순서를 적고 [mode]대로 끝남. */
object HolderProbe {
    /** 0이면 목록의 첫 값을 바로 돌려줌, 1이면 중단, 2면 [failure]를 바로 던짐. */
    @JvmField var mode = 0
    @JvmField var failure: Throwable? = null
    @JvmField val trace = mutableListOf<String>()
    @JvmField var seen: Continuation<Any?>? = null

    fun reset() {
        mode = 0
        failure = null
        trace.clear()
        seen = null
    }
}

fun <T> holderArg(xs: List<T>): List<T> {
    HolderProbe.trace += "arg"
    return xs
}

@Suppress("UNCHECKED_CAST")
suspend fun <T> holderLeaf(xs: List<T>): T = suspendCoroutineUninterceptedOrReturn { c ->
    HolderProbe.trace += "leaf"
    HolderProbe.seen = c as Continuation<Any?>
    when (HolderProbe.mode) {
        1 -> COROUTINE_SUSPENDED
        2 -> throw HolderProbe.failure!!
        else -> xs[0]
    }
}

/**
 * suspend 반환 도우미를 따로 둔 `<파일 클래스>$mutakt`에 모으는지 봄. 변이체를 켜지 않아도 사용자 클래스의 멤버·InnerClasses·
 * 클래스 파일·람다 이름이 일반 빌드와 같아야 하고, 도우미 이름은 변이체 번호와 상관없어야 함.
 *
 * 동작은 일반 빌드, 그리고 그 자리만 `g(a); return 0`으로 고친 소스를 일반 빌드한 것과 견줌. JVM 8과 17 대상 모두 봄.
 */
class SuspendReturnHolderTest {
    @AfterEach fun reset() {
        activeMutant = NO_MUTANT
        HolderProbe.reset()
    }

    private val header = """
        import dev.mutakt.compiler.holderArg
        import dev.mutakt.compiler.holderLeaf
    """.trimIndent()

    // 끝 호출을 바로 돌려주는 모양들. 값 클래스의 self는 this를 넘겨 피연산자 전체를 도우미로 옮기는 길을 탐.
    private val shapes = """
        suspend fun top(xs: List<Int>): Int = holderLeaf(holderArg(xs)) // @top
        class Repo { suspend fun load(xs: List<Int>): Int = holderLeaf(holderArg(xs)) } // @load
        object Obj { suspend fun get(xs: List<Int>): Int = holderLeaf(holderArg(xs)) } // @get
        interface Api { suspend fun dflt(xs: List<Int>): Int = holderLeaf(holderArg(xs)) } // @dflt
        class ApiImpl : Api
        @Suppress("mutakt") suspend fun <T> selfLeaf(v: V, xs: List<T>): T = holderLeaf(xs)
        @JvmInline value class V(val k: Int) {
            suspend fun own(xs: List<Int>): Int = holderLeaf(holderArg(xs)) // @own
            suspend fun self(xs: List<Int>): Int = selfLeaf(this, holderArg(xs)) // @self
        }
        suspend fun guarded(xs: List<Int>): Int = try { holderLeaf(holderArg(xs)) } catch (e: ArithmeticException) { -1 } // @guarded
        suspend fun withLambda(xs: List<Int>): Int {
            val f = { n: Int -> n }
            f(0)
            return holderLeaf(holderArg(xs)) // @withLambda
        }
    """.trimIndent()

    private val source = "$header\n$shapes"
    private val names = listOf("top", "load", "get", "dflt", "own", "self", "guarded", "withLambda")

    /** [name]의 반환만 원래 식을 한 번 계산하고 0을 돌려주게 고친 소스. */
    private fun edited(name: String): String = "$header\n" + shapes.lines().joinToString("\n") { line ->
        if (!line.trimEnd().endsWith("// @$name")) return@joinToString line
        val operand = when (name) {
            "self" -> "selfLeaf(this, holderArg(xs))"
            "guarded" -> "try { holderLeaf(holderArg(xs)) } catch (e: ArithmeticException) { -1 }"
            else -> "holderLeaf(holderArg(xs))"
        }
        val changed = if (name == "withLambda") line.replace("return $operand", "$operand; return 0")
        else line.replace("= $operand", "{ $operand; return 0 }")
        check(changed != line) { line }
        changed
    }

    private fun lineOf(name: String) = source.lines().indexOfFirst { it.trimEnd().endsWith("// @$name") } + 1

    private fun outputOf(loader: ClassLoader) = File((loader as URLClassLoader).urLs.single().toURI())

    /** 클래스마다 접근 플래그, 필드, 메서드(합성 포함), InnerClasses·EnclosingMethod 항목. 클래스 이름이 키임. */
    private fun shape(root: File): Map<String, List<String>> = root.walkTopDown().filter { it.extension == "class" }.associate { file ->
        val lines = mutableListOf<String>()
        var name = ""
        ClassReader(file.readBytes()).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visit(version: Int, access: Int, n: String, signature: String?, superName: String?, interfaces: Array<out String>?) {
                name = n
                lines += "class access=$access signature=$signature super=$superName"
            }
            override fun visitInnerClass(n: String, outer: String?, inner: String?, access: Int) {
                lines += "inner $n outer=$outer name=$inner access=$access"
            }
            override fun visitOuterClass(owner: String, n: String?, descriptor: String?) {
                lines += "enclosing $owner.$n$descriptor"
            }
            override fun visitField(access: Int, n: String, descriptor: String, signature: String?, value: Any?): FieldVisitor? {
                lines += "field $n$descriptor access=$access signature=$signature"
                return null
            }
            override fun visitMethod(access: Int, n: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                lines += "method $n$descriptor access=$access signature=$signature"
                return null
            }
        }, ClassReader.SKIP_CODE)
        name to lines.sorted()
    }

    private fun isHolder(name: String) = name.startsWith("SourceKt\$mutakt")

    private class Sink : Continuation<Any?> {
        override val context: CoroutineContext = EmptyCoroutineContext
        var calls = 0
        var value: Any? = null
        var error: Throwable? = null
        override fun resumeWith(result: Result<Any?>) {
            calls++
            value = result.getOrNull()
            error = result.exceptionOrNull()
        }
    }

    // 캐시된 값이 아니라 호출마다 새로 만든 박스여서 `===`가 의미를 가짐.
    private fun box(value: Int): Any = Integer::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(value)

    /** [name] 모양을 리플렉션으로 부름. 값 클래스 멤버는 `own-impl` 같은 static 메서드임. */
    private fun invoke(loader: ClassLoader, name: String, xs: List<Any?>, sink: Sink): Any? = when (name) {
        "top", "guarded", "withLambda", "defaults", "widened", "generic", "typed", "star" ->
            loader.loadClass("SourceKt").getMethod(name, List::class.java, Continuation::class.java).invoke(null, xs, sink)
        "load" -> loader.loadClass("Repo").let { it.getMethod(name, List::class.java, Continuation::class.java).invoke(it.getConstructor().newInstance(), xs, sink) }
        "get" -> loader.loadClass("Obj").let { it.getMethod(name, List::class.java, Continuation::class.java).invoke(it.getField("INSTANCE").get(null), xs, sink) }
        "dflt" -> loader.loadClass("Api").getMethod(name, List::class.java, Continuation::class.java)
            .invoke(loader.loadClass("ApiImpl").getConstructor().newInstance(), xs, sink)
        else -> loader.loadClass("V").declaredMethods.single { it.name.startsWith("$name-") && Modifier.isStatic(it.modifiers) }.invoke(null, 7, xs, sink)
    }

    /**
     * 한 번 부르고 끝날 때까지의 관찰. 값과 박스의 같음, 끝 호출이 받은 Continuation이 호출자의 것인지, 호출 순서, 던진 예외의 같음.
     * [resume]이 있으면 끝 호출을 중단시켰다가 그 결과로 이어 감.
     */
    private fun observe(loader: ClassLoader, name: String, element: Any?, failure: Throwable? = null, resume: Result<Any?>? = null): String {
        HolderProbe.reset()
        HolderProbe.mode = if (resume != null) 1 else if (failure != null) 2 else 0
        HolderProbe.failure = failure
        val sink = Sink()
        val first = try {
            invoke(loader, name, listOf(element), sink)
        } catch (ex: InvocationTargetException) {
            return "threw same=${ex.targetException === failure} ${ex.targetException.javaClass.name} trace=${HolderProbe.trace} sink=${sink.calls}"
        }
        val caller = HolderProbe.seen === sink
        if (resume == null) return "value=$first same=${first === element} caller=$caller trace=${HolderProbe.trace} sink=${sink.calls}"
        val suspended = first === COROUTINE_SUSPENDED
        HolderProbe.seen!!.resumeWith(resume)
        val expected = resume.getOrNull()
        return "suspended=$suspended caller=$caller trace=${HolderProbe.trace} calls=${sink.calls} value=${sink.value} " +
            "same=${sink.value === expected} error=${sink.error?.javaClass?.name} sameError=${sink.error === resume.exceptionOrNull()}"
    }

    /** 모든 모양을 바로 끝나는 값·null·예외와, 중단 뒤 값·실패·취소·잡히는 예외로 부른 관찰. */
    private fun observeAll(loader: ClassLoader): List<String> = names.flatMap { name ->
        val element = box(1000)
        listOf(
            observe(loader, name, element),
            observe(loader, name, null),
            observe(loader, name, element, failure = IllegalStateException("now")),
            observe(loader, name, element, failure = CancellationException("now")),
            observe(loader, name, element, resume = Result.success(element)),
            observe(loader, name, element, resume = Result.success(null)),
            observe(loader, name, element, resume = Result.failure(IllegalStateException("later"))),
            observe(loader, name, element, resume = Result.failure(CancellationException("later"))),
            observe(loader, name, element, resume = Result.failure(ArithmeticException("later"))),
        ).map { "$name $it" } + "$name members=${members(loader, owners.getValue(name))}"
    }

    private val owners = mapOf("top" to "SourceKt", "guarded" to "SourceKt", "withLambda" to "SourceKt", "load" to "Repo",
        "get" to "Obj", "dflt" to "Api", "own" to "V", "self" to "V")

    /** 리플렉션으로 보이는 [name] 클래스의 메서드·필드·중첩 클래스. */
    private fun members(loader: ClassLoader, name: String): List<String> = loader.loadClass(name).let { c ->
        (c.declaredMethods.map { it.toGenericString() } + c.declaredFields.map { it.toGenericString() } + c.declaredClasses.map { it.name }).sorted()
    }

    @Test
    fun aRenamedSuspendFacadeAndBothPartsOfAMultifileFacadeResumeIndependently(@TempDir dir: File) {
        fun source(facade: String, name: String, multifile: Boolean) = buildString {
            appendLine("@file:JvmName(\"$facade\")")
            if (multifile) appendLine("@file:JvmMultifileClass")
            appendLine("package facades")
            appendLine("import dev.mutakt.compiler.holderLeaf")
            appendLine("suspend fun $name(xs: List<Int>): Int = holderLeaf(xs)")
        }
        val first = source("SharedApi", "first", true)
        val second = File(dir, "Second.kt").apply { writeText(source("SharedApi", "second", true)) }
        val single = File(dir, "Standalone.kt").apply { writeText(source("SingleApi", "single", false)) }
        val sources = listOf(second.path, single.path)
        val original = compile(first, enabled = false, arguments = sources)
        val catalog = File(dir, "facades.tsv")
        val instrumented = compile(first, catalog, arguments = sources)
        for (facade in listOf("facades.SharedApi", "facades.SingleApi")) {
            assertEquals(members(original, facade), members(instrumented, facade), facade)
        }
        val holders = shape(outputOf(instrumented)).keys.filter { it.endsWith("\$mutakt") }.toSet()
        assertEquals(setOf("facades/SharedApi__SourceKt\$mutakt", "facades/SharedApi__SecondKt\$mutakt", "facades/SingleApi\$mutakt"), holders)

        fun resume(loader: ClassLoader, facade: String, name: String): Any? {
            HolderProbe.reset()
            HolderProbe.mode = 1
            val sink = Sink()
            val method = loader.loadClass(facade).getMethod(name, List::class.java, Continuation::class.java)
            assertSame(COROUTINE_SUSPENDED, method.invoke(null, listOf(11), sink))
            assertEquals(0, sink.calls)
            requireNotNull(HolderProbe.seen).resumeWith(Result.success(73))
            assertEquals(listOf("leaf"), HolderProbe.trace)
            assertEquals(1, sink.calls)
            assertEquals(null, sink.error)
            return sink.value
        }
        val functions = listOf(
            Triple("Source.kt", "facades.SharedApi", "first"),
            Triple("Second.kt", "facades.SharedApi", "second"),
            Triple("Standalone.kt", "facades.SingleApi", "single"),
        )
        val mutants = MutantCatalog.read(catalog)
        assertEquals(List(3) { "ZeroReturn" }, mutants.map { it.operator })
        val ids = mutants.associate { File(it.file).name to it.id }
        assertEquals(functions.map { it.first }.toSet(), ids.keys)
        for ((_, facade, name) in functions) assertEquals(73, resume(original, facade, name))
        for (selected in listOf(NO_MUTANT) + ids.values) {
            activeMutant = selected
            for ((file, facade, name) in functions) {
                assertEquals(if (selected == ids.getValue(file)) 0 else 73, resume(instrumented, facade, name), name)
            }
        }
    }

    @Test
    fun `user classes keep the members, inner classes, class files and lambda names of the plain build`() {
        for (target in listOf("1.8", "17")) for (lambdas in listOf("indy", "class")) {
            val arguments = listOf("-jvm-target", target, "-Xlambdas=$lambdas")
            val plain = shape(outputOf(compile(source, enabled = false, arguments = arguments)))
            val instrumented = compile(source, module = ":holder", arguments = arguments)
            val mutated = shape(outputOf(instrumented))
            assertEquals(plain, mutated.filterKeys { !isHolder(it) }, "$target $lambdas")
            assertTrue(mutated.keys.any(::isHolder), "$target $lambdas: ${mutated.keys}")
            // 도우미 클래스는 public이고 메서드는 public static임. 다른 모듈에 펼쳐진 inline 본문도 부름.
            val holder = mutated.getValue("SourceKt\$mutakt")
            assertEquals("class access=${Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER} signature=null super=java/lang/Object", holder.first())
            val methods = holder.filter { it.startsWith("method ") }
            // 값 클래스를 받는 도우미는 Kotlin이 이름 뒤에 `-해시`를 붙임.
            assertEquals(names.map { "$it\$mutakt0" }.sorted(), methods.map { it.removePrefix("method ").substringBefore('(').substringBefore('-') }.sorted())
            assertTrue(methods.all { "access=${Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL} " in it }, methods.toString())
            // 실행한 뒤 리플렉션으로 본 멤버도 같음.
            val regular = compile(source, enabled = false, arguments = arguments)
            for (id in listOf(NO_MUTANT, ":other#1", ":holder#99999")) {
                activeMutant = id
                observeAll(instrumented)
                for (name in listOf("SourceKt", "Repo", "Obj", "Api", "ApiImpl", "V")) {
                    assertEquals(members(regular, name), members(instrumented, name), "$target $lambdas $id $name")
                }
            }
        }
    }

    @Test
    fun `inactive, unrelated and active return mutants match the plain and the hand edited builds`(@TempDir dir: File) {
        for (target in listOf("1.8", "17")) {
            val arguments = listOf("-jvm-target", target)
            val catalog = File(dir, "$target.tsv")
            val instrumented = compile(source, catalog, module = ":holder", arguments = arguments)
            val plain = observeAll(compile(source, enabled = false, arguments = arguments))
            for (id in listOf(NO_MUTANT, ":other#1", ":holder#99999")) {
                activeMutant = id
                assertEquals(plain, observeAll(instrumented), "$target $id")
            }
            val mutants = MutantCatalog.read(catalog)
            assertEquals(names.map { lineOf(it) to "ZeroReturn" }, mutants.map { it.line to it.operator }, target)
            for (name in names) {
                val id = mutants.single { it.line == lineOf(name) }.id
                activeMutant = NO_MUTANT
                val expected = observeAll(compile(edited(name), enabled = false, arguments = arguments))
                assertNotEquals(plain, expected, name)
                activeMutant = id
                assertEquals(expected, observeAll(instrumented), "$target $name $id")
            }
        }
    }

    @Test
    fun aLocalBlockReturnStaysInsideTheSuspendOperandAfterResumption(@TempDir dir: File) {
        val src = "$header\nsuspend fun top(xs: List<Int>): Int = holderLeaf(holderArg(xs))"
        val catalog = File(dir, "block.tsv")
        val plugin = testFilePlugin(dir, WrapSuspendResult::class.java)
        val plain = compile(src, enabled = false, precedingPlugin = plugin)
        val edited = compile(src.replace("= holderLeaf(holderArg(xs))", "{ holderLeaf(holderArg(xs)); return 0 }"), enabled = false)
        val instrumented = compile(src, catalog, precedingPlugin = plugin)
        val site = MutantCatalog.read(catalog).single()
        assertEquals("ZeroReturn", site.operator)
        val failure = IllegalStateException("resume failed")
        fun results(loader: ClassLoader) = listOf(
            observe(loader, "top", 9),
            observe(loader, "top", 9, resume = Result.success(17)),
            observe(loader, "top", 9, resume = Result.failure(failure)),
        )
        val original = results(plain)
        val selected = results(edited)
        assertNotEquals(original.take(2), selected.take(2))
        // Replacing the last expression with a statement and a constant can remove tail delegation.
        assertTrue(original.last().endsWith("sameError=true"))
        assertTrue(selected.last().endsWith("sameError=true"))
        assertEquals(original, results(instrumented))
        activeMutant = site.id
        assertEquals(selected, results(instrumented))
    }

    @Test
    fun `helper names do not change when an earlier mutant is added`(@TempDir dir: File) {
        val first = File(dir, "first.tsv")
        val second = File(dir, "second.tsv")
        val before = shape(outputOf(compile(source, first, module = ":holder")))
        val earlier = "$header\nfun early(a: Int) = a + 1\nsuspend fun earlySuspend(xs: List<Int>): Int = holderLeaf(holderArg(xs))\n$shapes"
        val after = shape(outputOf(compile(earlier, second, module = ":holder")))
        // 앞에 변이체가 늘어 같은 자리의 번호가 밀림.
        assertNotEquals(MutantCatalog.read(first).map { it.id }, MutantCatalog.read(second).takeLast(names.size).map { it.id })
        // 사용자 클래스와 도우미 클래스 모두 늘어난 함수의 것 말고는 이름과 멤버가 그대로임.
        assertEquals(setOf("SourceKt\$mutakt\$earlySuspend\$mutakt0\$1"), after.keys - before.keys)
        for ((name, lines) in before) {
            assertEquals(lines, after.getValue(name).filterNot { "early" in it }, name)
        }
    }

    @Test
    fun `returns whose helper would need an accessor or a changing variable stay in the scope record`(@TempDir dir: File) {
        val src = """
            $header
            private suspend fun secret(xs: List<Int>): Int = holderLeaf(xs) // @secret
            suspend fun callsSecret(xs: List<Int>): Int = secret(xs) // @private
            open class Base {
                protected open suspend fun prot(xs: List<Int>): Int = holderLeaf(xs) // @prot
                open suspend fun callsProt(xs: List<Int>): Int = prot(xs) // @protected
            }
            class Derived : Base() { override suspend fun callsProt(xs: List<Int>): Int = super.callsProt(xs) } // @super
            suspend fun captured(xs: List<Int>): Int {
                suspend fun local(): Int = holderLeaf(xs) // @local
                return local() // @captured
            }
            suspend fun changing(xs: List<Int>): Int {
                var ys = xs
                ys = holderArg(ys)
                return try { holderLeaf(ys) } catch (e: ArithmeticException) { -1 } // @var
            }
            @Suppress("mutakt") suspend inline fun <reified T> typedLeaf(xs: List<Any>): Int = holderLeaf(if (xs[0] is T) listOf(1) else listOf(0))
            suspend inline fun <reified T> reified(xs: List<Any>): Int = typedLeaf<T>(xs) // @reified
        """.trimIndent()
        val lines = src.lines()
        fun line(tag: String) = lines.indexOfFirst { it.trimEnd().endsWith("// @$tag") } + 1
        val catalog = File(dir, "mutants.tsv")
        val instrumented = compile(src, catalog, module = ":holder")
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "suspend_return" }
        val expected = mapOf(
            "private" to "needs an accessor", "protected" to "needs an accessor", "super" to "needs an accessor",
            "captured" to "needs an accessor", "var" to "can change before the call", "reified" to "inline expansion",
        )
        assertEquals(expected.keys.map(::line).sorted(), skipped.map { it[2].toInt() }.sorted())
        for ((tag, reason) in expected) assertTrue(skipped.single { it[2].toInt() == line(tag) }[4].contains(reason), "$tag ${skipped}")
        assertEquals(listOf("secret", "prot", "local").map(::line).sorted(), MutantCatalog.read(catalog).map { it.line }.sorted())
        // 빠진 자리는 사용자 클래스에 아무것도 더하지 않고, 남은 자리의 도우미만 도우미 클래스에 있음.
        val plain = shape(outputOf(compile(src, enabled = false)))
        val mutated = shape(outputOf(instrumented))
        assertEquals(plain, mutated.filterKeys { !isHolder(it) })
        assertEquals(setOf("secret\$mutakt0", "prot\$mutakt0", "local\$mutakt0"),
            mutated.getValue("SourceKt\$mutakt").filter { it.startsWith("method ") }.map { it.removePrefix("method ").substringBefore('(') }.toSet())
    }

    @Test
    fun aSuspendOperandKeepsItsLocalClassesCallableReferencesAndFieldAccesses(@TempDir dir: File) {
        val src = """
            $header
            import dev.mutakt.compiler.JavaFieldFixture
            @Suppress("mutakt") fun value(x: Any): Int = 7
            suspend fun field(xs: List<Int>): Int = if (xs.isEmpty()) JavaFieldFixture(7).number else holderLeaf(xs)
            suspend fun klass(xs: List<Int>): Int {
                class Local
                return if (xs.isEmpty()) value(Local::class) else holderLeaf(xs)
            }
            suspend fun instance(xs: List<Int>): Int = if (xs.isEmpty()) value(object {}) else holderLeaf(xs)
            suspend fun reference(xs: List<Int>): Int = if (xs.isEmpty()) value(::value) else holderLeaf(xs)
        """.trimIndent()
        val catalog = File(dir, "mutants.tsv")
        val original = compile(src, enabled = false)
        val edited = compile(src, catalog)
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "suspend_return" }
        val expected = linkedMapOf(
            "field" to "accesses a field", "klass" to "uses a local class",
            "instance" to "must keep its JVM identity", "reference" to "must keep its JVM identity",
        )
        assertEquals(expected.size, skipped.size, skipped.toString())
        for ((name, reason) in expected) {
            val line = src.lines().indexOfFirst { if (name == "klass") "value(Local::class)" in it else "fun $name(" in it } + 1
            val record = skipped.single { it[2].toInt() == line }
            assertTrue(reason in record[4], record.toString())
            for (xs in listOf(emptyList(), listOf(13))) {
                fun read(loader: ClassLoader) = loader.loadClass("SourceKt").getMethod(name, List::class.java, Continuation::class.java)
                    .invoke(null, xs, Sink())
                assertEquals(if (xs.isEmpty()) 7 else 13, read(original), name)
                assertEquals(read(original), read(edited), name)
            }
        }
        assertTrue(MutantCatalog.read(catalog).none { it.operator == "ZeroReturn" })
        assertEquals(shape(outputOf(original)), shape(outputOf(edited)))
    }

    @Test
    fun `a public inline function calls its helper from a consumer in another module and package`(@TempDir dir: File) {
        val producer = """
            package lib
            import dev.mutakt.compiler.holderLeaf
            suspend inline fun forward(xs: List<Int>): Int = holderLeaf(xs)
        """.trimIndent()
        val consumerSource = """
            package app
            suspend fun use(xs: List<Int>): Int = lib.forward(xs)
        """.trimIndent()
        for (target in listOf("1.8", "17")) {
            val arguments = listOf("-jvm-target", target)
            val libCatalog = File(dir, "lib-$target.tsv")
            val library = compile(producer, libCatalog, module = ":lib", arguments = arguments) as URLClassLoader
            val produced = shape(outputOf(library))
            assertEquals(shape(outputOf(compile(producer, enabled = false, arguments = arguments))),
                produced.filterKeys { !it.startsWith("lib/SourceKt\$mutakt") }, target)
            assertTrue("lib/SourceKt\$mutakt" in produced, target)
            val forward = MutantCatalog.read(libCatalog).single().id
            fun consumer(catalog: File?) = URLClassLoader(
                (compile(consumerSource, catalog, module = ":app", enabled = catalog != null, arguments = arguments,
                    additionalClasspath = listOf(outputOf(library))) as URLClassLoader).urLs, library)
            val appCatalog = File(dir, "app-$target.tsv")
            val plain = consumer(null)
            val instrumented = consumer(appCatalog)
            // 소비자에는 생산자의 도우미 클래스가 펼쳐지지 않음.
            assertEquals(shape(File(plain.urLs.single().toURI())),
                shape(File(instrumented.urLs.single().toURI())).filterKeys { !it.startsWith("app/SourceKt\$mutakt") })
            val own = MutantCatalog.read(appCatalog).map { it.id }
            for (id in listOf(NO_MUTANT, ":other#1", forward) + own) {
                activeMutant = id
                for (loader in listOf(plain, instrumented)) {
                    val selected = id == forward || (loader === instrumented && id in own)
                    val element = box(1000)
                    for (park in listOf(false, true)) {
                        HolderProbe.reset()
                        HolderProbe.mode = if (park) 1 else 0
                        val sink = Sink()
                        val result = loader.loadClass("app.SourceKt").getMethod("use", List::class.java, Continuation::class.java)
                            .invoke(null, listOf(element), sink)
                        val context = "$target $id ${loader === instrumented} $park"
                        assertEquals(listOf("leaf"), HolderProbe.trace, context)
                        assertEquals(!selected, HolderProbe.seen === sink, context)
                        if (!park) {
                            if (selected) assertEquals(0, result, context) else assertSame(element, result, context)
                            continue
                        }
                        assertSame(COROUTINE_SUSPENDED, result, context)
                        HolderProbe.seen!!.resumeWith(Result.success(element))
                        assertEquals(1, sink.calls, context)
                        if (selected) assertEquals(0, sink.value, context) else assertSame(element, sink.value, context)
                    }
                }
            }
        }
    }

    @Test
    fun sharingAndLiftingArgumentsPreserveEvaluationAcrossSuspension(@TempDir dir: File) {
        val definitions = """
            $header
            @Suppress("mutakt") internal suspend fun read(xs: List<Int>, fallback: List<Int> = holderArg(xs)): Int = holderLeaf(fallback)
            class Box
            object Token
            @Suppress("mutakt") suspend fun inspect(xs: List<Int>, a: Any?, b: Any? = null, c: Any? = null, d: Any? = null, e: Any? = null): Int =
                holderLeaf(xs)
            class Outer<T>(val xs: List<Int>, val t: T) {
                inner class Inner<U>(val u: U) {
                    suspend fun get(): Int = inspect(holderArg(xs), t, u)
                }
            }
            @Suppress("mutakt") suspend fun generic(xs: List<Int>): Int = Outer(xs, 2).Inner("a").get()
            @Suppress("mutakt") suspend fun typed(xs: List<Int>): Int = lift<Int>(xs)
        """.trimIndent()
        val bodies = linkedMapOf(
            "defaults" to "read(holderArg(xs))",
            "widened" to "inspect(xs, holderArg(xs), 1, Box(), Token, { 7 })",
            "star" to "inspect(xs, xs as List<*>)",
            "lift" to "inspect(xs, xs as List<Map<*, T>>)",
        )
        fun source(replace: Boolean) = buildString {
            appendLine(if (replace) definitions.replace("= inspect(holderArg(xs), t, u)", "{ inspect(holderArg(xs), t, u); return 0 }") else definitions)
            for ((name, body) in bodies) {
                val inline = if (name == "lift") "inline fun <reified T>" else "fun"
                val expression = if (replace) "{ $body; return 0 }" else "= $body"
                appendLine("suspend $inline $name(xs: List<Int>): Int $expression")
            }
        }
        val catalog = File(dir, "shared.tsv")
        val original = compile(source(false), enabled = false)
        val edited = compile(source(true), enabled = false)
        val instrumented = compile(source(false), catalog)
        val returns = MutantCatalog.read(catalog).filter { it.operator == "ZeroReturn" }
        assertEquals(5, returns.size, File(dir, SCOPE_FILE_NAME).readText())
        val failure = IllegalArgumentException("failure")
        for ((entry, declaration) in mapOf("defaults" to "defaults", "widened" to "widened",
            "generic" to "get", "typed" to "lift", "star" to "star")) {
            val line = source(false).lines().indexOfFirst { " $declaration(" in it && "suspend" in it } + 1
            val site = returns.single { it.line == line }
            fun run(loader: ClassLoader) = listOf(
                observe(loader, entry, 17),
                observe(loader, entry, 17, resume = Result.success(91)),
                observe(loader, entry, 17, resume = Result.failure(failure)),
                observe(loader, entry, 17, failure = failure),
            )
            activeMutant = NO_MUTANT
            val expected = run(original)
            assertEquals(expected, run(instrumented), entry)
            val changed = run(edited)
            assertNotEquals(expected.take(2), changed.take(2), entry)
            activeMutant = site.id
            assertEquals(changed, run(instrumented), entry)
        }
    }

    @Test
    fun nestedLocalTypesAndChangingCapturesStayOutOfTheFileHelper(@TempDir dir: File) {
        val src = """
            $header
            @Suppress("mutakt") suspend fun read(xs: List<Int>, token: List<*>): Int = holderLeaf(xs)
            @Suppress("mutakt") suspend inline fun immediate(n: Int = 19): Int = n
            suspend fun local(xs: List<Int>): Int {
                class Local
                val nested: List<Map<*, List<Local?>>> = emptyList()
                return read(xs, nested)
            }
            suspend fun changing(xs: List<Int>): Int {
                var result = 1
                return try { result = holderLeaf(xs); result } finally { result = 0 }
            }
            suspend fun omitted(xs: List<Int>): Int = immediate()
            suspend fun safe(xs: List<Int>): Int {
                val nested: List<Map<*, List<String?>>> = emptyList()
                return read(xs, nested)
            }
        """.trimIndent()
        val catalog = File(dir, "local.tsv")
        val original = compile(src, enabled = false)
        val measured = compile(src, catalog)
        val lines = File(dir, SCOPE_FILE_NAME).readLines().map { it.split('\t') }.filter { it[0] == "suspend_return" }
        for ((text, reason) in mapOf("return read" to "local class", "return try" to "variable", "fun omitted" to "inline expansion")) {
            val line = src.lines().indexOfFirst { text in it } + 1
            assertTrue(lines.any { it[2].toInt() == line && reason in it[4] }, lines.toString())
        }
        val site = MutantCatalog.read(catalog).single { it.operator == "ZeroReturn" }
        assertEquals(src.lines().indexOfLast { "return read" in it } + 1, site.line)
        for (name in listOf("local", "changing", "omitted", "safe")) {
            fun invoke(loader: ClassLoader) = loader.call(name, listOf(5), Sink())
            activeMutant = NO_MUTANT
            val result = invoke(original)
            assertEquals(result, invoke(measured))
            activeMutant = site.id
            assertEquals(if (name == "safe") 0 else result, invoke(measured))
        }
    }

    @Test
    fun immediateResumeFromTheIntrinsicPreservesFailureIdentity(@TempDir dir: File) {
        val src = """
            import kotlin.coroutines.*
            import kotlin.coroutines.intrinsics.*
            suspend fun dispatch(failure: Throwable?): Int = suspendCoroutineUninterceptedOrReturn { c ->
                if (failure == null) c.resume(13) else c.resumeWithException(failure)
                COROUTINE_SUSPENDED
            }
        """.trimIndent()
        val catalog = File(dir, "intrinsic.tsv")
        val original = compile(src, enabled = false)
        val measured = compile(src, catalog)
        val site = MutantCatalog.read(catalog).single { it.operator == "ZeroReturn" }
        fun checkOutcome(loader: ClassLoader, failure: Throwable?, expected: Int?) {
            val sink = Sink()
            assertSame(COROUTINE_SUSPENDED, loader.call("dispatch", failure, sink))
            assertEquals(1, sink.calls)
            assertEquals(expected, sink.value)
            assertSame(failure, sink.error)
        }
        val failure = CancellationException("stopped")
        for (loader in listOf(original, measured)) {
            checkOutcome(loader, null, 13)
            checkOutcome(loader, failure, null)
        }
        activeMutant = site.id
        checkOutcome(measured, null, 0)
        checkOutcome(measured, failure, null)
    }

    @Test
    fun nestedClassHelpersCopyOnlyVisibleTypeParameters(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") suspend fun leaf(values: List<*>): Int = values.size
            class Outer<T> {
                class Nested<U> {
                    suspend fun compute(values: List<U>): Int = leaf(values)
                }
            }
            @Suppress("mutakt") suspend fun read() = Outer.Nested<Int>().compute(listOf(3, 5))
        """.trimIndent()
        val catalog = File(dir, "nested.tsv")
        val loader = compile(source, catalog)
        val helper = loader.loadClass("SourceKt\$mutakt").declaredMethods.single()
        assertEquals(1, helper.typeParameters.size, helper.toGenericString())
        val site = MutantCatalog.read(catalog).single()
        assertEquals("ZeroReturn", site.operator)
        assertEquals(2, loader.call("read", Sink()))
        activeMutant = site.id
        assertEquals(0, loader.call("read", Sink()))
    }

    @Test
    fun changingArgumentsKeepValueClassesAndSuspendingConversionsInScope(@TempDir dir: File) {
        val source = """
            @JvmInline value class Value(val count: Int)
            @Suppress("mutakt") suspend fun leaf(arg: Any): Int = 8
            @Suppress("mutakt") suspend fun convert(x: Int): Int = x
            @Suppress("mutakt") suspend fun readValue(x: Value): Int = x.count
            suspend fun byValue(v: Value): Int {
                var local = v
                return readValue(local)
            }
            suspend fun byCall(n: Int): Int {
                var local = n
                return leaf(convert(local))
            }
            suspend fun safe(n: Int): Int = convert(n)
            @Suppress("mutakt") suspend fun read() = listOf(byValue(Value(5)), byCall(7), safe(9))
        """.trimIndent()
        val catalog = File(dir, "representation.tsv")
        val loader = compile(source, catalog)
        val skipped = File(dir, SCOPE_FILE_NAME).readLines().filter { it.startsWith("suspend_return\t") }
        assertEquals(2, skipped.count { "variable that can change" in it }, skipped.toString())
        val site = MutantCatalog.read(catalog).single { it.operator == "ZeroReturn" }
        assertTrue("fun safe(" in source.lines()[site.line - 1])
        assertEquals(listOf(5, 8, 9), loader.call("read", Sink()))
        activeMutant = site.id
        assertEquals(listOf(5, 8, 0), loader.call("read", Sink()))
    }

    @Test
    fun aNestedCastKeepsItsReifiedTypeInTheCaller(@TempDir dir: File) {
        val source = """
            @Suppress("mutakt") suspend fun leaf(x: Any?): Int = 7
            suspend inline fun <reified T> typed(x: Any?): Int =
                if (x == null) leaf(x) else leaf(x as List<Map<*, T>>)
            suspend fun ordinary(x: Any?): Int =
                if (x == null) leaf(x) else leaf(x as List<Map<*, String>>)
            @Suppress("mutakt") suspend fun read(x: Any?) = listOf(typed<String>(x), ordinary(x))
        """.trimIndent()
        val catalog = File(dir, "types.tsv")
        val loader = compile(source, catalog)
        val site = MutantCatalog.read(catalog).single { it.operator == "ZeroReturn" }
        assertTrue("Map<*, String>" in source.lines()[site.line - 1])
        for (arg in listOf(null, listOf(mapOf(1 to "a")))) {
            activeMutant = NO_MUTANT
            assertEquals(listOf(7, 7), loader.call("read", arg, Sink()))
            activeMutant = site.id
            assertEquals(listOf(7, 0), loader.call("read", arg, Sink()))
        }
    }
}
