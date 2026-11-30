package dev.mutakt.compiler

import java.io.File

/** 변이 범위 기록 파일의 이름. 변이체 목록 파일과 같은 디렉터리에 씀. */
const val SCOPE_FILE_NAME = "scope.tsv"

/**
 * 컴파일러가 변이하지 않았거나 어떻게 변이했는지 남기는 기록. 변이체 목록 옆의 [SCOPE_FILE_NAME]으로 씀.
 *
 * 첫 줄은 머리글이고 그 뒤로 한 줄에 하나씩 `kind`, `file`, `line`, `name`, `detail`을 탭으로 나눠 적음. 값에 든 `\`·탭·
 * 줄바꿈은 `\\`·`\t`·`\r`·`\n`으로 바꿈. 값이 없는 칸은 `-`임. 열 순서를 바꾸면 gradle-plugin의 `parseScope`도 함께
 * 바꿀 것.
 */
class ScopeRecord {
    private val rows = mutableListOf<String>()

    /** 한 줄을 더함. [line]이 `null`이면 `-`로 적음. */
    fun add(kind: String, file: String = "-", line: Int? = null, name: String = "-", detail: String = "-") {
        rows += row(kind, file, line, name, detail)
    }

    /** Group consecutive lines that actually contain skipped sites. Gaps can contain separately mutated code. */
    internal fun skippedLines(file: String, name: String, reason: String, lines: Sequence<Int>) {
        val sorted = lines.filter { it > 0 }.toSortedSet().iterator()
        if (!sorted.hasNext()) return
        var first = sorted.next()
        var last = first
        for (line in sorted) {
            if (line - last > 1) {
                add("skipped_range", file, first, name, "reason=$reason;end_line=$last")
                first = line
            }
            last = line
        }
        add("skipped_range", file, first, name, "reason=$reason;end_line=$last")
    }

    /** 머리글과 지금까지의 줄로 [target]을 새로 씀. */
    fun write(target: File) {
        target.parentFile?.mkdirs()
        target.writeText(render())
    }

    internal fun render() = rows.joinToString("", prefix = "$HEADER\n") { "$it\n" }

    internal companion object {
        const val HEADER = "kind\tfile\tline\tname\tdetail"

        fun row(kind: String, file: String, line: Int?, name: String, detail: String): String =
            listOf(kind, file, line?.toString() ?: "-", name, detail).joinToString("\t", transform = ::escape)

        private fun escape(value: String) = value
            .replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")
    }
}

/** 코드를 생성하는 단계(병렬일 수 있음)에서 이미 쓴 기록 파일에 줄을 덧붙임. */
object ScopeFile {
    @Synchronized
    fun append(target: File, kind: String, file: String = "-", line: Int? = null, name: String = "-", detail: String = "-") {
        target.parentFile?.mkdirs()
        if (!target.isFile) target.writeText(ScopeRecord.HEADER + "\n")
        target.appendText(ScopeRecord.row(kind, file, line, name, detail) + "\n")
    }
}
