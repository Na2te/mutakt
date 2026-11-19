package dev.mutakt.compiler

import java.io.File

/**
 * 넣은 변이체 하나.
 *
 * @property id 변이체 번호(`:app#3`). 러너가 이 번호로 변이체를 켬.
 * @property operator 변이체를 만든 연산자 이름(`NegateComparison` 등).
 * @property file 소스 파일의 절대 경로.
 * @property line 1부터 세는 줄 번호.
 * @property column 1부터 세는 열 번호. 한 줄에 있는 비교들을 가름.
 */
data class Mutant(val id: String, val operator: String, val file: String, val line: Int, val column: Int)

/**
 * 변이체 목록 파일. 컴파일러 플러그인이 쓰고 러너가 읽음.
 *
 * 첫 줄은 머리글, 그 뒤로 변이체 하나당 한 줄의 탭 구분 텍스트임. 열 순서를 바꾸면 러너도 함께 바꿔야 함.
 */
object MutantCatalog {
    private const val HEADER = "id\toperator\tfile\tline\tcolumn"

    fun write(target: File, mutants: List<Mutant>) {
        target.parentFile?.mkdirs()
        target.writeText(render(mutants))
    }

    internal fun render(mutants: List<Mutant>) =
        mutants.joinToString("\n", prefix = "$HEADER\n") { "${it.id}\t${it.operator}\t${it.file}\t${it.line}\t${it.column}" }

    fun read(source: File): List<Mutant> = source.readLines().drop(1).filter { it.isNotBlank() }.map { line ->
        val (id, operator, file, number, column) = line.split('\t')
        Mutant(id, operator, file, number.toInt(), column.toInt())
    }
}
