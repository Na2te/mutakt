package dev.mutakt.runner

import java.io.File
import kotlin.concurrent.thread

/**
 * 러너가 기대는 잠금 파일이 아직 그 이름에 있는지 지켜봄. 하나라도 잃었으면 테스트 JVM을 끝내고 러너를 바로 끝냄.
 *
 * POSIX에서는 쥐는 동안 잠금 파일이나 그 디렉터리가 지워질 수 있음(`.gradle`을 지움, `clean`이 `build/tmp/mutate`를 지움).
 * 그러면 다른 실행이 같은 이름에 새 잠금을 잡고 같은 작업 파일로 시작할 수 있어, 이 러너의 판정도 그 실행의 파일도 믿을
 * 수 없음. 그래서 [start]한 뒤 [INTERVAL_MILLIS]마다, 그리고 판정을 결과 파일에 적기 직전마다 [check]함. 잃었으면 새 테스트를
 * 띄우지 않고 [EXIT_LOCK_LOST]로 끝남. 작업 디렉터리는 이제 다른 실행의 것일 수 있어 아무것도 지우거나 쓰지 않음. 남은 실행
 * 디렉터리와 복사본은 강제로 끝난 러너의 것처럼 다음 러너가 치움.
 *
 * @param locks 잠금 파일과, 그 이름이 아직 잠근 파일을 가리키면 참인 확인. 확인은 가벼워야 함(파일 속성이나 작은 내용만 읽음).
 * @param workDir 알림에 보여 줄 작업 디렉터리.
 */
internal class LockWatch(private val locks: List<Pair<File, () -> Boolean>>, private val workDir: File) {
    /** 잃은 잠금이 있으면 멈춰 돌아오지 않음. 없으면 바로 돌아옴. */
    fun check() {
        locks.firstOrNull { (_, held) -> !held() }?.let { (file, _) -> stop(file) }
    }

    /** 데몬 스레드에서 [INTERVAL_MILLIS]마다 [check]함. 쥐는 동안 잠금 파일을 지우지 못하는 OS(Windows)에서는 띄우지 않음. */
    fun start() {
        if (WorkDirLock.DELETION_REFUSED) return
        thread(isDaemon = true, name = "mutakt-lock-watch") {
            while (true) {
                check()
                Thread.sleep(INTERVAL_MILLIS)
            }
        }
    }

    /** 두 스레드가 함께 잃은 것을 봐도 한 번만 알리고 끝냄. 뒤에 온 스레드는 JVM이 끝날 때까지 기다림. */
    @Synchronized
    private fun stop(file: File) {
        System.err.println(
            "mutakt: the lock file $file was deleted or replaced while this run held it, so another mutation run may have " +
                "started on the same files in $workDir. Stopping the test JVMs; no further mutants are judged.",
        )
        // Gradle이 사라졌을 때(main)처럼 끝나기를 기다리지 않음. 기다리는 동안 실행 스레드가 결과 없이 끝난 테스트 JVM을 보고
        // 새 JVM을 띄울 수 있음. 그 사이 막 뜬 감독 JVM은 러너가 끝나면 스스로 끝냄([ProcessTreeMain]).
        ProcessHandle.current().descendants().forEach { it.destroyForcibly() }
        Runtime.getRuntime().halt(EXIT_LOCK_LOST)
    }

    companion object {
        /** 확인 간격. 잃은 뒤 1초 안에 멈추도록 짧게 둠. */
        const val INTERVAL_MILLIS = 250L
    }
}
