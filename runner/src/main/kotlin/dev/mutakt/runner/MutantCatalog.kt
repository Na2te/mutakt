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

/**
 * 컴파일러 플러그인이 쓴 변이체 목록 파일. 첫 줄은 머리글, 그 뒤로 변이체 하나당 한 줄의 탭 구분 텍스트임.
 *
 * 컴파일러 플러그인의 `MutantCatalog`를 쓰지 않고 따로 읽음. 컴파일러 플러그인은 Java 17용이고, 러너는 테스트 JVM과
 * 같은 JDK(11 이상)에서 돌아서 그 클래스를 읽지 못할 수 있음. 열 순서를 바꾸면 양쪽을 함께 바꿔야 함.
 */
object MutantCatalog {
    fun read(source: File): List<Mutant> = source.readLines().drop(1).filter { it.isNotBlank() }.map { line ->
        val (id, operator, file, number, column) = line.split('\t')
        Mutant(id, operator, file, number.toInt(), column.toInt())
    }
}
