package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.opentest4j.TestAbortedException
import java.nio.charset.Charset

class NonAsciiNameTest {
    // 앞의 셋은 한국어 Windows·Linux CI·영어 Windows, 뒤의 셋은 뒤쪽 후보를 쓰는 그리스어·러시아어·일본어 Windows의 인코딩.
    @ParameterizedTest
    @ValueSource(strings = ["x-windows-949", "UTF-8", "windows-1252", "windows-1253", "windows-1251", "windows-31j"])
    fun `picks a name with letters outside ASCII and a space that the encoding can write`(encoding: String) {
        val charset = Charset.forName(encoding)
        val name = nonAsciiName(charset)
        assertTrue(name.any { it.code > 0x7F } && ' ' in name && charset.newEncoder().canEncode(name), name)
    }

    @Test
    fun `skips the test where only ASCII can be written`() {
        assertThrows<TestAbortedException> { nonAsciiName(Charsets.US_ASCII) }
    }
}
