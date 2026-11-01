@file:JvmName("MutantSwitch")

package dev.mutakt.runtime

/** JVM 시작 때 켤 변이체 번호를 받는 시스템 프로퍼티 이름. */
public const val MUTANT_PROPERTY: String = "mutakt.mutant"

/** 아무 변이체도 켜지 않았을 때의 [activeMutant] 값. */
public const val NO_MUTANT: Long = -1L

/**
 * 지금 켜진 변이체 번호.
 *
 * 변이를 넣은 코드가 변이 지점마다 이 값을 읽음. 러너는 실행마다 테스트 JVM을 새로 띄우며 [MUTANT_PROPERTY]로
 * 번호를 넘기고, JVM이 시작할 때 그 번호가 이 값이 됨. 운영 코드는 이 값을 쓰지 않음. 쓰기가 열려 있는 것은 JVM
 * 하나에서 변이체를 바꿔 가며 확인하는 테스트 때문임.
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
