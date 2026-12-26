package dev.mutakt.jvm

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** A non-test class with a long-valued annotation. Each tag can be damaged independently. */
internal fun annotatedHelper(longTag: Int = 5, valueTag: Char = 'J'): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        fun utf8(text: String) {
            out.writeByte(1)
            out.writeUTF(text)
        }
        fun classRef(index: Int) {
            out.writeByte(7)
            out.writeShort(index)
        }
        out.writeInt(0xCAFEBABE.toInt())
        out.writeShort(0)
        out.writeShort(52)
        out.writeShort(10)
        out.writeByte(longTag)
        out.writeLong(42L) // A long occupies slots 1 and 2.
        classRef(4)
        utf8("fixture/Helper")
        classRef(6)
        utf8("java/lang/Object")
        utf8("RuntimeVisibleAnnotations")
        utf8("Lfixture/Marker;")
        utf8("value")

        out.writeShort(0x0021) // public, super
        out.writeShort(3)
        out.writeShort(5)
        repeat(3) { out.writeShort(0) } // interfaces, fields, methods
        out.writeShort(1)
        out.writeShort(7)
        out.writeInt(11)
        out.writeShort(1) // @Marker(value = 42L)
        out.writeShort(8)
        out.writeShort(1)
        out.writeShort(9)
        out.writeByte(valueTag.code)
        out.writeShort(1)
    }
    return bytes.toByteArray()
}
