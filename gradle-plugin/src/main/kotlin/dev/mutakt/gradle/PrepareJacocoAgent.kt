package dev.mutakt.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.util.zip.ZipFile

/** JaCoCo의 배포 jar에서 에이전트를 실행 단계에 꺼내므로 `clean`과 구성 캐시를 함께 써도 사라지지 않음. */
@DisableCachingByDefault(because = "Copies one entry from the locally cached JaCoCo distribution")
abstract class PrepareJacocoAgent : DefaultTask() {
    @get:Classpath
    abstract val distribution: ConfigurableFileCollection

    @get:OutputFile
    abstract val agent: RegularFileProperty

    @TaskAction
    fun extract() {
        ZipFile(distribution.singleFile).use { zip ->
            val entry = checkNotNull(zip.getEntry("jacocoagent.jar")) { "JaCoCo distribution has no jacocoagent.jar" }
            val target = agent.get().asFile
            target.parentFile.mkdirs()
            zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
        }
    }
}
