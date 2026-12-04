plugins {
    alias(libs.plugins.kotlin.jvm)
}

// An independently runnable slice of the actual Gradle plugin. No copied production
// code or alternate assertions: the ordinary test and the mutation run use these files.
val pluginSources = rootProject.layout.projectDirectory.dir("gradle-plugin/src")
kotlin.sourceSets {
    main {
        kotlin.setSrcDirs(listOf(pluginSources.dir("main/kotlin")))
        kotlin.include("dev/mutakt/gradle/MutationReportAggregation.kt")
    }
    test {
        kotlin.setSrcDirs(listOf(pluginSources.dir("test/kotlin")))
        kotlin.include("dev/mutakt/gradle/MutationReportAggregationTest.kt")
    }
}

dependencies {
    implementation(gradleApi())
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test { useJUnitPlatform() }

if (providers.gradleProperty("mutakt").orNull == "true") {
    val results = layout.buildDirectory.dir("mutakt")
    val source = pluginSources.file("main/kotlin/dev/mutakt/gradle/MutationReportAggregation.kt").asFile.canonicalFile
    tasks.register("checkSelfMutations") {
        group = "verification"
        description = "Requires the report aggregation tests to kill every mutation in their production source"
        dependsOn("mutate")
        val catalog = results.map { it.file("catalog/mutants.tsv").asFile }
        val report = results.map { it.file("report.tsv").asFile }
        val run = results.map { it.file("run-metadata.tsv").asFile }
        inputs.files(catalog, report, run)
        doLast {
            val metadata = run.get().readLines().drop(1).associate { it.substringBefore('\t') to it.substringAfter('\t') }
            check(metadata["status"] == "completed" && metadata["score_unavailable_reason"] == "") {
                "Incomplete self-mutation report: ${metadata["status"]}, ${metadata["score_unavailable_reason"]}"
            }
            val catalogLines = catalog.get().readLines()
            check(catalogLines.firstOrNull() == "id\toperator\tfile\tline\tcolumn") { "Invalid self-mutation catalog header" }
            val points = catalogLines.drop(1).map { it.split('\t') }
            check(points.isNotEmpty() && points.all { it.size == 5 && File(it[2]).canonicalFile == source }) {
                "Expected a nonempty catalog for $source"
            }
            val expected = points.associate { it.first() to it.drop(1) }
            val rows = report.get().readLines().map { it.split('\t') }
            check(expected.size == points.size && rows.size == points.size && metadata["catalog_mutants"] == points.size.toString() &&
                metadata["report_rows"] == rows.size.toString() && rows.all { it.size >= 6 } &&
                rows.map { it[0] }.toSet() == expected.keys) { "Self-mutation catalog and report counts or IDs disagree" }
            val incomplete = rows.mapNotNull { row ->
                val point = listOf(row[1], row[2], row[3], row[5])
                check(point == expected[row[0]]) { "Self-mutation report identifies the wrong source for ${row[0]}: $point" }
                if (row[4] == "KILLED") null else "${row[2]}:${row[3]}:${row[5]}  ${row[1]}  ${row[4]}"
            }
            check(incomplete.isEmpty()) { "Report aggregation mutations still open:\n${incomplete.joinToString("\n")}" }
            logger.lifecycle("Report aggregation tests killed all ${rows.size} catalogued mutations in ${source.name}")
        }
    }
}
