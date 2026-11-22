package dev.mutakt.runner

import java.io.File

/**
 * 넣은 변이체 하나. 컴파일러 플러그인이 목록 파일에 적은 한 줄임.
 *
 * @property id 변이체 번호(`:app#3`). 이 번호로 변이체를 켬.
 * @property operator 변이체를 만든 연산자 이름(`NegateComparison` 등).
 * @property file 소스 파일의 절대 경로.
 * @property line 1부터 세는 줄 번호.
 * @property column 1부터 세는 열 번호.
 */
data class Mutant(val id: String, val operator: String, val file: String, val line: Int, val column: Int)

/** 목록 파일이 컴파일러 플러그인이 쓰는 형식이 아님. 판정을 시작하지 않고 어디가 잘못됐는지 알림. */
internal class InvalidCatalogException(message: String) : IllegalStateException(message)

/**
 * 변이체 번호가 런타임이 켜는 꼴인지. `<모듈 문자열>#<순번>`이고 모듈은 비어 있거나 `#`을 담아도 되며, 순번은 마지막 `#` 뒤의
 * ASCII 숫자뿐인 `Int` 범위의 십진 표기임(0 말고는 0으로 시작하지 않음). 러너는 런타임 클래스 없이도 돌 수 있어 같은 규칙을
 * 여기에 따로 적음. 런타임의 `MutantSwitch`와 어긋나지 않는지는 테스트가 확인함.
 */
internal fun isCanonicalMutantId(id: String): Boolean {
    val suffix = id.substringAfterLast('#', "")
    val index = suffix.toIntOrNull() ?: return false
    return index >= 0 && suffix == index.toString()
}

/**
 * 컴파일러 플러그인이 쓴 변이체 목록 파일. 첫 줄은 머리글, 그 뒤로 변이체 하나당 한 줄의 탭 구분 텍스트임.
 *
 * 컴파일러 플러그인의 `MutantCatalog`를 쓰지 않고 따로 읽음. 컴파일러 플러그인은 Java 17용이고, 러너는 테스트 JVM과
 * 같은 JDK(11 이상)에서 돌아서 그 클래스를 읽지 못할 수 있음. 열 순서를 바꾸면 양쪽을 함께 바꿔야 함.
 *
 * 머리글이 없거나 한 줄이 다섯 칸이 아니거나, 번호가 [isCanonicalMutantId]가 아니거나 되풀이되거나, 연산자·파일이 비었거나,
 * 줄·열이 1 이상의 `Int`가 아니면 [InvalidCatalogException]을 던짐. 그대로 읽으면 첫 변이체가 조용히 빠지거나 다른 변이체를
 * 켜거나 아무것도 켜지 않은 실행을 판정하게 됨.
 */
object MutantCatalog {
    private const val HEADER = "id\toperator\tfile\tline\tcolumn"

    fun read(source: File): List<Mutant> {
        val lines = source.readLines()
        if (lines.firstOrNull() != HEADER) {
            throw InvalidCatalogException("mutakt: $source is not a mutant catalog: its first line must be the header `$HEADER`")
        }
        val ids = HashSet<String>()
        return lines.withIndex().drop(1).filter { it.value.isNotBlank() }.map { (index, line) ->
            fun invalid(reason: String): Nothing =
                throw InvalidCatalogException("mutakt: invalid mutant catalog $source, line ${index + 1}: $reason")
            fun position(text: String, what: String) = text.toIntOrNull()?.takeIf { it >= 1 } ?: invalid("`$text` is not a $what of 1 or more")
            val fields = line.split('\t')
            if (fields.size != 5) invalid("expected 5 tab-separated fields but found ${fields.size}")
            val (id, operator, file, number, column) = fields
            if (!isCanonicalMutantId(id)) invalid("`$id` is not a mutant id of the form <module>#<index> with a canonical decimal index")
            if (!ids.add(id)) invalid("mutant id `$id` appears more than once")
            if (operator.isBlank()) invalid("the operator is empty")
            if (file.isBlank()) invalid("the file is empty")
            Mutant(id, operator, file, position(number, "line number"), position(column, "column number"))
        }
    }
}
