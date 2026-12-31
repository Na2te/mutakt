package dev.mutakt.runner

import kotlin.math.abs

/**
 * 실행 기록의 주인이 살아 있을 수 있으면 임시 디렉터리를 남긴다.
 * PID가 손상됐을 때 조회에 실패한 것으로 간주해 정리하면 실행 중인 테스트의 파일을 지울 수 있다.
 */
internal fun ownerAlive(
    pid: String,
    start: String,
    lookup: (Long) -> ProcessHandle? = { ProcessHandle.of(it).orElse(null) },
): Boolean {
    val number = pid.toLongOrNull() ?: return true
    if (number <= 0 || number.toString() != pid) return true
    val handle = lookup(number) ?: return false
    if (!handle.isAlive) return false
    val recorded = start.toLongOrNull() ?: return true
    val actual = handle.info().startInstant().orElse(null)?.toEpochMilli() ?: return true
    // 시작 시각을 읽는 방법에 따라 조금 어긋날 수 있어 1초 안이면 같은 프로세스로 봄.
    return abs(actual - recorded) < 1000
}
