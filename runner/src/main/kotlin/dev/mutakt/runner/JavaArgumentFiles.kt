package dev.mutakt.runner

import dev.mutakt.jvm.javaArgumentFileTokens
import java.io.File
import java.io.IOException

/**
 * `java`가 받을 인자 [args]에서 `@` 인자 파일을 그 안의 인자로 펼친 목록. 순서는 `java`가 읽는 순서 그대로라, 같은 프로퍼티는
 * 마지막 값이 `java`가 쓰는 값임.
 *
 * `@` 하나뿐인 인자는 보통 인자이고 `@@`로 시작하는 인자는 `@` 하나로 시작하는 보통 인자임. `--disable-@files` 뒤의
 * 인자는 펼치지 않음. 상대 경로는 [workingDir] 기준이고, 인자 파일은 `java`처럼 OS 기본 인코딩으로 읽음. 인자 파일 안의
 * `@`는 `java`도 펼치지 않음. 없거나 읽지 못하는 파일은 빼고 펼침(그러면 `java`가 뜨지 못함).
 */
internal fun expandJavaArgumentFiles(args: List<String>, workingDir: File): List<String> {
    val expanded = mutableListOf<String>()
    var expanding = true
    for (arg in args) {
        when {
            !expanding -> expanded += arg
            arg == "--disable-@files" -> {
                expanding = false
                expanded += arg
            }
            arg == "@" -> expanded += arg
            arg.startsWith("@@") -> expanded += arg.substring(1)
            arg.startsWith("@") -> {
                val file = File(arg.substring(1)).let { if (it.isAbsolute) it else File(workingDir, it.path) }
                expanded += try {
                    javaArgumentFileTokens(file.readBytes(), nativeCharset)
                } catch (e: IOException) {
                    emptyList()
                }
            }
            else -> expanded += arg
        }
    }
    return expanded
}
