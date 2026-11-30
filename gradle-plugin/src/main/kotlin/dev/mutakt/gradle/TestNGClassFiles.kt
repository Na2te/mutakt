package dev.mutakt.gradle

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

internal class TestNGSelection(val classes: List<String>, val outsideEngine: String?)

/**
 * Gradle의 `useTestNG()`가 고른 클래스와, 그중 직접 실행(JUnit Platform의 `testng` 엔진)이 빠뜨리는 첫 클래스.
 *
 * Gradle의 TestNG 탐지(`TestNGTestClassDetector`)는 `@Test`뿐 아니라 `@BeforeSuite`·`@AfterSuite`·`@BeforeTest`·
 * `@AfterTest`·`@BeforeGroups`·`@AfterGroups`·`@Factory`가 붙은 메서드가 있는 클래스도 TestNG에 넘김. TestNG는 그 클래스의
 * 스위트 훅을 다른 클래스의 테스트 전후에 돌림. `testng` 엔진은 클래스나 메서드에 `@Test`가 있는 클래스만 골라서, 훅만 있는
 * 클래스는 돌지 않음. 그러면 `test`와 다른 조건으로 판정함.
 *
 * - Gradle처럼 상위 클래스를 따라감. 추상 클래스의 메서드는 보지 않음(Gradle도 보지 않음).
 * - 엔진이 고르는지는 상위 클래스까지의 `@Test`로 봄. 인터페이스나 찾지 못한 상위 클래스의 `@Test`는 보지 않아, 의심스러우면
 *   이 클래스를 돌려줌. 그러면 Gradle 실행 방식으로 돌아 느릴 뿐 판정은 `test`와 같음.
 * - Gradle은 클래스에 붙은 `@Test`는 추상 클래스에서도 보지만 인터페이스를 따라가지는 않음.
 * - 읽지 못하는 클래스 파일은 Gradle처럼 후보에 남김.
 *
 * @param candidates 돌릴 테스트 클래스의 내부 이름(`a/b/C`)과 그 클래스 파일.
 * @param classFile 상위 클래스를 찾는 곳. 내부 이름의 클래스 파일 내용을 돌려주고, 없으면 null.
 */
internal fun gradleTestNGSelection(candidates: Map<String, File>, classFile: (String) -> ByteArray?): TestNGSelection {
    val cache = HashMap<String, TestNGFacts?>()
    fun facts(name: String): TestNGFacts? = cache.getOrPut(name) {
        val bytes = candidates[name]?.let { file -> runCatching { file.readBytes() }.getOrNull() } ?: classFile(name)
        bytes?.let { readTestNGFacts(it) ?: unreadableClass }
    }
    val selected = mutableListOf<String>()
    var outsideEngine: String? = null
    for (name in candidates.keys) {
        val candidate = facts(name) ?: unreadableClass
        if (candidate.isAbstract) continue
        var gradleSelects = false
        var engineHasTest = false
        val visited = hashSetOf<String>()
        var current: String? = name
        while (current != null && current != "java/lang/Object" && visited.add(current)) {
            val step = if (current == name) candidate else facts(current) ?: break
            gradleSelects = gradleSelects || step.classTest || (!step.isAbstract && (step.methodTest || step.hasHook))
            engineHasTest = engineHasTest || step.classTest || step.methodTest
            current = step.superName
        }
        if (gradleSelects) {
            val binaryName = name.replace('/', '.')
            selected += binaryName
            if (!engineHasTest && outsideEngine == null) outsideEngine = binaryName
        }
    }
    return TestNGSelection(selected, outsideEngine)
}

/**
 * [files](디렉터리와 jar)에서 클래스 파일을 찾음. 앞의 항목이 이김. 연 jar는 [close]로 닫음.
 */
internal class ClassFileLookup(private val files: List<File>) : AutoCloseable {
    private val jars = HashMap<File, ZipFile?>()

    fun read(internalName: String): ByteArray? {
        val entry = "$internalName.class"
        for (file in files) {
            if (file.isDirectory) {
                val classFile = File(file, entry)
                if (classFile.isFile) return runCatching { classFile.readBytes() }.getOrNull()
            } else if (file.isFile) {
                val jar = jars.getOrPut(file) { runCatching { ZipFile(file) }.getOrNull() } ?: continue
                val found = jar.getEntry(entry) ?: continue
                return try {
                    jar.getInputStream(found).use { it.readBytes() }
                } catch (e: IOException) {
                    null
                }
            }
        }
        return null
    }

    override fun close() {
        jars.values.forEach { runCatching { it?.close() } }
    }
}

/**
 * TestNG 탐지에 쓰는 클래스 파일의 사실.
 *
 * @property hasHook 메서드에 [TESTNG_HOOKS] 중 하나가 붙음.
 * @property isAbstract `ACC_ABSTRACT`(인터페이스 포함).
 */
private class TestNGFacts(val classTest: Boolean, val methodTest: Boolean, val hasHook: Boolean, val isAbstract: Boolean, val superName: String?)

// Gradle treats an unreadable class file as a test and lets the framework report the actual error.
private val unreadableClass = TestNGFacts(classTest = true, methodTest = false, hasHook = false, isAbstract = false, superName = null)

private const val TESTNG_TEST = "Lorg/testng/annotations/Test;"

/** Gradle이 `@Test` 말고도 테스트 클래스의 표시로 보는 TestNG 메서드 주석. */
private val TESTNG_HOOKS = listOf("BeforeSuite", "AfterSuite", "BeforeTest", "AfterTest", "BeforeGroups", "AfterGroups", "Factory")
    .map { "Lorg/testng/annotations/$it;" }.toSet()

private const val ACC_ABSTRACT = 0x0400

/**
 * 클래스 파일에서 [TestNGFacts]를 읽음. 모양이 맞지 않으면 null. 상수 풀과 클래스·메서드의 `Runtime(In)VisibleAnnotations`만
 * 봄. ASM의 `visitAnnotation`처럼 보이는 주석과 보이지 않는 주석을 함께 봄.
 */
private fun readTestNGFacts(bytes: ByteArray): TestNGFacts? = try {
    DataInputStream(ByteArrayInputStream(bytes)).use { readTestNGFacts(it) }
} catch (e: Exception) {
    null
}

private fun readTestNGFacts(input: DataInputStream): TestNGFacts? {
    if (input.readInt() != 0xCAFEBABE.toInt()) return null
    input.skipFully(4)
    val utf8 = arrayOfNulls<String>(input.readUnsignedShort())
    val classNameIndex = IntArray(utf8.size)
    var index = 1
    while (index < utf8.size) {
        when (val tag = input.readUnsignedByte()) {
            1 -> utf8[index] = input.readUTF()
            7 -> classNameIndex[index] = input.readUnsignedShort()
            8, 16, 19, 20 -> input.skipFully(2)
            15 -> input.skipFully(3)
            3, 4, 9, 10, 11, 12, 17, 18 -> input.skipFully(4)
            5, 6 -> {
                input.skipFully(8)
                index++
            }
            else -> error("constant pool tag $tag")
        }
        index++
    }
    fun className(classIndex: Int): String? = if (classIndex == 0) null else utf8[classNameIndex[classIndex]]

    val access = input.readUnsignedShort()
    input.skipFully(2)
    val superName = className(input.readUnsignedShort())
    input.skipFully(2 * input.readUnsignedShort())
    var methodTest = false
    var classTest = false
    var hasHook = false
    fun attributes(onAnnotations: (List<String?>) -> Unit) = repeat(input.readUnsignedShort()) {
        val name = utf8[input.readUnsignedShort()]
        val length = input.readInt()
        if (name == "RuntimeVisibleAnnotations" || name == "RuntimeInvisibleAnnotations") {
            onAnnotations(List(input.readUnsignedShort()) { annotation(input, utf8) })
        } else {
            input.skipFully(length)
        }
    }
    // 필드의 주석은 탐지에 쓰지 않음.
    repeat(input.readUnsignedShort()) {
        input.skipFully(6)
        attributes { }
    }
    repeat(input.readUnsignedShort()) {
        input.skipFully(6)
        attributes { types ->
            methodTest = methodTest || TESTNG_TEST in types
            hasHook = hasHook || types.any { it in TESTNG_HOOKS }
        }
    }
    attributes { types -> classTest = classTest || TESTNG_TEST in types }
    return TestNGFacts(classTest, methodTest, hasHook, (access and ACC_ABSTRACT) != 0, superName)
}

/** 주석 하나를 읽고 그 타입 서술자를 돌려줌. 값은 읽고 버림. */
private fun annotation(input: DataInputStream, utf8: Array<String?>): String? {
    val type = utf8[input.readUnsignedShort()]
    repeat(input.readUnsignedShort()) {
        input.skipFully(2)
        skipElementValue(input, utf8)
    }
    return type
}

private fun skipElementValue(input: DataInputStream, utf8: Array<String?>) {
    when (val tag = input.readUnsignedByte().toChar()) {
        'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> input.skipFully(2)
        'e' -> input.skipFully(4)
        '@' -> annotation(input, utf8)
        '[' -> repeat(input.readUnsignedShort()) { skipElementValue(input, utf8) }
        else -> error("element value tag $tag")
    }
}

private fun DataInputStream.skipFully(count: Int) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skipBytes(remaining)
        if (skipped <= 0) throw EOFException()
        remaining -= skipped
    }
}
