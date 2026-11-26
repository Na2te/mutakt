package dev.mutakt.runner

import java.io.ByteArrayInputStream
import java.io.DataInputStream

/**
 * `useJUnit()`의 `test`가 [internalName] 클래스를 돌리는지. Gradle의 JUnit 4 탐지(`JUnitDetector`)와 같은 규칙임.
 *
 * - 클래스나 상위 클래스에 `@RunWith`가 붙었거나 메서드에 `@Test`가 붙었으면, 또는 상위 클래스가 `TestCase`류이면 고름.
 * - 추상 클래스·인터페이스와 `static` 없는 안쪽 클래스는 빼고, `suite()`만 있는 클래스도 뺌.
 * - Gradle처럼 클래스를 불러오지 않고 클래스 파일만 읽음. 리플렉션은 도우미 메서드의 반환·매개변수 타입까지 풀어서
 *   `testCompileOnly` 타입이 실행 클래스패스에 없으면 `NoClassDefFoundError`로 실패함. `test`는 그 클래스를 고르지 않고 통과함.
 * - 상위 클래스 파일을 찾지 못하면 테스트가 아니라고 봄. 읽지 못하는 클래스 파일은 테스트로 봄. 둘 다 Gradle과 같음.
 *
 * [classFile]은 내부 이름(`a/b/C`)의 클래스 파일 내용을 돌려줌. 없으면 null.
 */
internal fun isGradleJUnit4Test(internalName: String, classFile: (String) -> ByteArray?): Boolean {
    // `test`가 넘긴 이름이라 파일이 있어야 함. 없으면 고르고, 그 오류는 JUnit이 알림.
    val candidate = readJUnit4Facts(classFile(internalName) ?: return true) ?: return true
    if (candidate.isAbstract) return false
    if (candidate.isTest) return true
    val visited = hashSetOf(internalName)
    var superName = candidate.superName
    while (superName != null && visited.add(superName)) {
        if (superName in junit3CaseClasses) return true
        if (superName == "java/lang/Object") return false
        val facts = readJUnit4Facts(classFile(superName) ?: return false) ?: return true
        if (facts.isTest) return true
        superName = facts.superName
    }
    return false
}

/** Gradle이 상위 클래스를 따라가다 바로 테스트로 보는 JUnit 3 기반 클래스. */
private val junit3CaseClasses = setOf("junit/framework/TestCase", "groovy/util/GroovyTestCase", "groovy/test/GroovyTestCase")

/**
 * JUnit 4 탐지에 쓰는 클래스 파일의 사실.
 *
 * @property isTest 클래스에 `@RunWith`, 메서드에 `@Test`가 붙음.
 * @property isAbstract `ACC_ABSTRACT`이거나 `static` 없는 안쪽 클래스(Gradle이 추상으로 셈).
 */
private class JUnit4Facts(val isTest: Boolean, val isAbstract: Boolean, val superName: String?)

private const val RUN_WITH = "Lorg/junit/runner/RunWith;"
private const val TEST = "Lorg/junit/Test;"
private const val ACC_STATIC = 0x0008
private const val ACC_ABSTRACT = 0x0400

/**
 * 클래스 파일에서 [JUnit4Facts]를 읽음. 모양이 맞지 않으면 null.
 *
 * 상수 풀, 클래스·메서드의 `Runtime(In)VisibleAnnotations`, `InnerClasses`만 봄. ASM의 `visitAnnotation`처럼 보이는
 * 주석과 보이지 않는 주석을 함께 봄.
 */
private fun readJUnit4Facts(bytes: ByteArray): JUnit4Facts? = try {
    DataInputStream(ByteArrayInputStream(bytes)).use { input -> readJUnit4Facts(input) }
} catch (e: Exception) {
    null
}

private fun readJUnit4Facts(input: DataInputStream): JUnit4Facts? {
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
    val thisName = className(input.readUnsignedShort())
    val superName = className(input.readUnsignedShort())
    input.skipFully(2 * input.readUnsignedShort())
    var isTest = false
    var nonStaticInner = false
    repeat(input.readUnsignedShort()) { skipMember(input) }
    repeat(input.readUnsignedShort()) {
        input.skipFully(6)
        repeat(input.readUnsignedShort()) {
            val name = utf8[input.readUnsignedShort()]
            val length = input.readInt()
            if (isAnnotations(name)) isTest = annotationTypes(input, utf8).any { it == TEST } || isTest else input.skipFully(length)
        }
    }
    repeat(input.readUnsignedShort()) {
        val name = utf8[input.readUnsignedShort()]
        val length = input.readInt()
        when {
            isAnnotations(name) -> isTest = annotationTypes(input, utf8).any { it == RUN_WITH } || isTest
            name == "InnerClasses" -> repeat(input.readUnsignedShort()) {
                val inner = className(input.readUnsignedShort())
                input.skipFully(4)
                val flags = input.readUnsignedShort()
                if (inner == thisName && (flags and ACC_STATIC) == 0) nonStaticInner = true
            }
            else -> input.skipFully(length)
        }
    }
    return JUnit4Facts(isTest, (access and ACC_ABSTRACT) != 0 || nonStaticInner, superName)
}

private fun isAnnotations(attribute: String?) = attribute == "RuntimeVisibleAnnotations" || attribute == "RuntimeInvisibleAnnotations"

/** 필드 하나를 건너뜀. 필드의 주석은 JUnit 4 탐지에 쓰지 않음. */
private fun skipMember(input: DataInputStream) {
    input.skipFully(6)
    repeat(input.readUnsignedShort()) {
        input.skipFully(2)
        input.skipFully(input.readInt())
    }
}

/** 주석 속성에 든 맨 바깥 주석들의 타입 서술자. 값은 읽고 버림. */
private fun annotationTypes(input: DataInputStream, utf8: Array<String?>): List<String?> =
    List(input.readUnsignedShort()) { annotation(input, utf8) }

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
        if (skipped <= 0) throw java.io.EOFException()
        remaining -= skipped
    }
}
