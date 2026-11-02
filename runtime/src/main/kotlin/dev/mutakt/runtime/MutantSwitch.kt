@file:JvmName("MutantSwitch")

package dev.mutakt.runtime

/** JVM 시작 때 켤 변이체 번호를 받는 시스템 프로퍼티 이름. */
public const val MUTANT_PROPERTY: String = "mutakt.mutant"

/** 아무 변이체도 켜지 않았을 때의 [activeMutant] 값. */
public const val NO_MUTANT: String = ""

/** 켜진 변이체. 경로와 순번을 나눠 둬서, 변이 지점에서 순번부터 비교할 수 있음. */
private class ActiveMutant(val module: String, val index: Int)

@Volatile
private var active: ActiveMutant? = parse(System.getProperty(MUTANT_PROPERTY) ?: NO_MUTANT)

/**
 * 지금 켜진 변이체 번호. `<모듈 경로>#<모듈 안 순번>` 꼴임(`:app#3`). 이 꼴이 아니면 아무것도 켜지 않음.
 *
 * 러너는 실행마다 테스트 JVM을 새로 띄우며 [MUTANT_PROPERTY]로 번호를 넘기고, JVM이 시작할 때 그 번호가 이 값이 됨.
 * 운영 코드는 이 값을 쓰지 않음. 쓰기가 열려 있는 것은 JVM 하나에서 변이체를 바꿔 가며 확인하는 테스트 때문임.
 */
public var activeMutant: String
    get() = active?.let { "${it.module}#${it.index}" } ?: NO_MUTANT
    set(value) {
        active = parse(value)
    }

private fun parse(id: String): ActiveMutant? {
    val separator = id.lastIndexOf('#')
    if (separator < 0) return null
    val index = id.substring(separator + 1).toIntOrNull() ?: return null
    return ActiveMutant(id.substring(0, separator), index)
}

/**
 * 모듈 [module]의 [index]번 변이체가 켜져 있는지 알려 줌.
 *
 * 컴파일러 플러그인이 변이 지점을 `if (isMutantActive(module, index)) 변이된 식 else 원래 식`으로 바꾸며 이 함수를
 * 부르게 함. 이름·패키지를 바꾸면 컴파일러 플러그인이 찾지 못해 컴파일이 실패함. 변이 지점은 반복문 안에서 아주 자주
 * 불릴 수 있어, 순번을 먼저 비교해 문자열 비교를 줄임.
 */
public fun isMutantActive(module: String, index: Int): Boolean {
    val current = active ?: return false
    return current.index == index && current.module == module
}
