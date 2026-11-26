package dev.mutakt.runner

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
                    javaArgumentFileTokens(String(file.readBytes(), nativeCharset))
                } catch (e: IOException) {
                    emptyList()
                }
            }
            else -> expanded += arg
        }
    }
    return expanded
}

/**
 * `java`의 `@` 인자 파일을 인자로 나눔. 공백·줄바꿈이 인자를 가르고 따옴표(`"`, `'`) 안의 공백은 인자에 듦. `\`는 따옴표
 * 안에서만 이스케이프임(`\n`·`\t`·`\r`·`\f`, 줄 끝의 `\`는 다음 줄 앞 공백을 건너뛰어 이음). 따옴표 밖의 `#`부터 줄 끝까지는
 * 주석임. 따옴표 안에서 줄이 바뀌면 그 인자가 끝남.
 *
 * Gradle 플러그인의 같은 이름 함수와 같은 규칙임. 러너는 플러그인 코드를 받지 않아 따로 둠.
 */
internal fun javaArgumentFileTokens(text: String): List<String> {
    val tokens = mutableListOf<String>()
    val token = StringBuilder()
    var started = false
    var quote: Char? = null
    fun end() {
        if (started) tokens += token.toString()
        token.clear()
        started = false
    }
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        when {
            quote != null && ch == quote -> quote = null
            quote != null && (ch == '\n' || ch == '\r') -> {
                quote = null
                end()
            }
            quote != null && ch == '\\' && i + 1 < text.length -> {
                i++
                when (val next = text[i]) {
                    'n' -> token.append('\n')
                    't' -> token.append('\t')
                    'r' -> token.append('\r')
                    'f' -> token.append('\u000c')
                    '\n', '\r' -> while (i + 1 < text.length && text[i + 1] in JAVA_ARGUMENT_SPACE) i++
                    else -> token.append(next)
                }
            }
            quote != null -> token.append(ch)
            ch in JAVA_ARGUMENT_SPACE -> end()
            ch == '#' -> {
                end()
                while (i + 1 < text.length && text[i + 1] != '\n' && text[i + 1] != '\r') i++
            }
            ch == '"' || ch == '\'' -> {
                quote = ch
                started = true
            }
            else -> {
                token.append(ch)
                started = true
            }
        }
        i++
    }
    end()
    return tokens
}

/** `java` 인자 파일에서 인자를 가르는 글자. */
private const val JAVA_ARGUMENT_SPACE = " \t\n\r\u000c"
