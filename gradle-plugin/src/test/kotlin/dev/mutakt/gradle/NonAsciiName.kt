package dev.mutakt.gradle

import org.junit.jupiter.api.Assumptions.abort
import java.nio.charset.Charset

/**
 * ASCII 밖 글자와 공백이 든 디렉터리 이름. 후보 중 [encoding]으로 쓸 수 있는 첫 이름임. 없으면 테스트를 건너뜀.
 *
 * 프로젝트 경로는 러너의 명령줄과 테스트 JVM의 인자 파일을 거침. 둘 다 플랫폼 인코딩이라 거기 없는 글자는 `?`가 됨.
 * 한글로 고정하면 영어 Windows(windows-1252) 같은 PC에서 mutakt와 상관없이 실패함. ASCII 이름으로 대신하지 않음.
 * 그러면 시험하는 것 없이 통과함.
 */
fun nonAsciiName(encoding: Charset = Charset.forName(System.getProperty("native.encoding"))): String =
    // 한글은 한국어 Windows와 UTF-8을 쓰는 Linux·macOS용. 나머지는 차례로 라틴 문자(windows-1252 등), 그리스 문자
    // (windows-1253, 일본어·번체 중국어 Windows), 키릴 문자(windows-1251)용임.
    listOf("한글 경로", "café ü", "Γεια σου", "Привет мир").firstOrNull { encoding.newEncoder().canEncode(it) }
        ?: abort("$encoding can write none of the non-ASCII candidate names")
