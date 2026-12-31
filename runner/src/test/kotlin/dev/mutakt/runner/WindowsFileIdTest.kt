package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WindowsFileIdTest {
    @Test
    fun aVolumeNumberAloneCannotIdentifyAFile() {
        val volume = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertNull(WindowsFiles.formatFileId(volume + ByteArray(16)))
        val first = ByteArray(16).apply { this[0] = 1 }
        val last = ByteArray(16).apply { this[15] = 0xfe.toByte() }
        assertEquals("0102030405060708" + "01" + "00".repeat(15), WindowsFiles.formatFileId(volume + first))
        assertEquals("0102030405060708" + "00".repeat(15) + "fe", WindowsFiles.formatFileId(volume + last))
        assertEquals("00".repeat(8) + "ff".repeat(16), WindowsFiles.formatFileId(ByteArray(8) + ByteArray(16) { -1 }))
    }
}
