@file:JvmName("MutantSwitch")

package dev.mutakt.runtime

/** JVM 시작 때 켤 변이체 번호를 받는 시스템 프로퍼티 이름. */
public const val MUTANT_PROPERTY: String = "mutakt.mutant"

/** 아무 변이체도 켜지 않았을 때의 [activeMutant] 값. */
public const val NO_MUTANT: Long = -1L

/**
 * 지금 켜진 변이체 번호.
 *
 * 변이를 넣은 코드가 변이 지점마다 이 값을 읽음. 러너는 다시 컴파일하거나 JVM을 새로 띄우지 않고
 * 이 값만 바꿔 다음 변이체로 넘어감. 러너 스레드가 쓰고 테스트 스레드가 읽어서 `@Volatile`임.
 */
@Volatile
public var activeMutant: Long = System.getProperty(MUTANT_PROPERTY)?.toLongOrNull() ?: NO_MUTANT

/**
 * 변이체 [id]가 켜져 있는지 알려 줌.
 *
 * 컴파일러 플러그인이 변이 지점을 `if (isMutantActive(id)) 변이된 식 else 원래 식`으로 바꾸며 이 함수를
 * 부르게 함. 이름·패키지를 바꾸면 컴파일러 플러그인이 찾지 못해 컴파일이 실패함.
 */
public fun isMutantActive(id: Long): Boolean = activeMutant == id
