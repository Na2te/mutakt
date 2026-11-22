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

    /**
     * 목록 파일을 읽음. 머리글이 없거나, 한 줄이 다섯 칸이 아니거나, 번호(`<모듈>#<순번>`, 순번은 ASCII 숫자뿐인 정규 `Int`
     * 십진 표기)가 맞지 않거나 되풀이되거나, 연산자·파일이 비었거나, 줄·열이 1 이상의 `Int`가 아니면 [IllegalArgumentException]임.
     * 머리글 없이 첫 줄을 버리면 첫 변이체가 조용히 빠짐.
     */
    fun read(source: File): List<Mutant> {
        val lines = source.readLines()
        require(lines.firstOrNull() == HEADER) { "$source is not a mutant catalog: its first line must be the header" }
        val ids = HashSet<String>()
        return lines.withIndex().drop(1).filter { it.value.isNotBlank() }.map { (index, line) ->
            val where = "invalid mutant catalog $source, line ${index + 1}"
            val fields = line.split('\t')
            require(fields.size == 5) { "$where: expected 5 tab-separated fields but found ${fields.size}" }
            val (id, operator, file, number, column) = fields
            val serial = id.substringAfterLast('#', "")
            val indexNumber = serial.toIntOrNull()
            require(indexNumber != null && indexNumber >= 0 && serial == indexNumber.toString()) { "$where: `$id` is not a canonical mutant id" }
            require(ids.add(id)) { "$where: mutant id `$id` appears more than once" }
            require(operator.isNotBlank() && file.isNotBlank()) { "$where: the operator and the file must not be empty" }
            val sourceLine = number.toIntOrNull()
            val sourceColumn = column.toIntOrNull()
            require(sourceLine != null && sourceLine > 0 && sourceColumn != null && sourceColumn > 0) {
                "$where: the line and the column must be 1 or more"
            }
            Mutant(id, operator, file, sourceLine, sourceColumn)
        }
    }
}
