plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Exercise the catalog format, the Gradle report reader and runner cleanup decisions.
// Use the modules' production files and their ordinary tests directly.
val sources = listOf(
    "compiler-plugin" to "dev/mutakt/compiler/MutantCatalog.kt",
    "runner" to "dev/mutakt/runner/MutantCatalog.kt",
    "runner" to "dev/mutakt/runner/RunOwner.kt",
    "gradle-plugin" to "dev/mutakt/gradle/MutationReportAggregation.kt",
)
val sourceRoot = rootProject.layout.projectDirectory
val modules = sources.map { it.first }.distinct()
kotlin.sourceSets {
    main {
        kotlin.setSrcDirs(modules.map { sourceRoot.dir("$it/src/main/kotlin") })
        kotlin.include(sources.map { it.second })
    }
    test {
        kotlin.srcDirs((modules + "shared").map { sourceRoot.dir("$it/src/test/kotlin") })
        kotlin.include(
            "dev/mutakt/compiler/MutantCatalogFormatTest.kt",
            "dev/mutakt/runner/MutantCatalogTest.kt",
            "dev/mutakt/runner/RunOwnerTest.kt",
            "dev/mutakt/testing/IsolatedMutantRuntime.kt",
            "dev/mutakt/gradle/MutationReportAggregationTest.kt",
            "dev/mutakt/gradle/CatalogContractTest.kt",
        )
    }
}

dependencies {
    implementation(gradleApi())
    testImplementation(project(":runtime"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test { useJUnitPlatform() }

if (providers.gradleProperty("mutakt").orNull == "true") {
    val results = layout.buildDirectory.dir("mutakt")
    val expectedFiles = sources.map { (module, path) -> sourceRoot.file("$module/src/main/kotlin/$path").asFile.canonicalFile }.toSet()
    val fullCatalogs = if (providers.gradleProperty("selfMutaktVerifyModules").orNull == "true") {
        val version = providers.gradleProperty("selfMutaktVersion").get()
        (modules + "compiler-plugin-25").associateWith { module ->
            sourceRoot.dir("build/self-mutation/$version/modules/$module/mutakt/catalog").asFile
        }
    } else emptyMap()
    val defaultCompiler = libs.versions.kotlin.get()
    val nextCompiler = libs.versions.kotlin25.get()
    tasks.register("checkSelfMutations") {
        group = "verification"
        description = "Requires tests to kill every mutation in the selected mutakt sources"
        dependsOn("mutate")
        val catalog = results.map { it.file("catalog/mutants.tsv").asFile }
        val report = results.map { it.file("report.tsv").asFile }
        val run = results.map { it.file("run-metadata.tsv").asFile }
        inputs.files(catalog, report, run)
        inputs.files(fullCatalogs.values)
        doLast {
            val metadata = run.get().readLines().drop(1).associate { it.substringBefore('\t') to it.substringAfter('\t') }
            check(metadata["status"] == "completed" && metadata["score_unavailable_reason"] == "") {
                "Incomplete self-mutation report: ${metadata["status"]}, ${metadata["score_unavailable_reason"]}"
            }
            val catalogLines = catalog.get().readLines()
            check(catalogLines.firstOrNull() == "id\toperator\tfile\tline\tcolumn") { "Invalid self-mutation catalog header" }
            val points = catalogLines.drop(1).map { it.split('\t') }
            check(points.all { it.size == 5 }) { "Malformed self-mutation catalog" }
            val byFile = points.groupBy { File(it[2]).canonicalFile }
            check(byFile.keys == expectedFiles) {
                "Expected mutations in every source $expectedFiles, got ${byFile.keys}"
            }
            // Module-local IDs differ. Preserve duplicate sites at the same position.
            fun sites(rows: List<List<String>>) = rows.groupingBy { row ->
                listOf(row[1], File(row[2]).canonicalPath, row[3], row[4])
            }.eachCount()
            for ((module, dir) in fullCatalogs) {
                val scope = File(dir, "scope.tsv").readLines()
                val compiler = if (module == "compiler-plugin-25") nextCompiler else defaultCompiler
                check("module\t-\t-\t:$module\t-" in scope && "kotlin\t-\t-\t$compiler\t-" in scope) {
                    "Expected $module to run with Kotlin $compiler"
                }
                val complete = File(dir, "mutants.tsv").readLines()
                check(complete.firstOrNull() == catalogLines.first()) { "Invalid catalog header for $module" }
                val all = complete.drop(1).map { it.split('\t') }
                check(all.isNotEmpty() && all.all { it.size == 5 }) { "Empty or malformed catalog for $module" }
                val sourceModule = if (module == "compiler-plugin-25") "compiler-plugin" else module
                val selected = points.filter { File(it[2]).canonicalFile.startsWith(sourceRoot.dir(sourceModule).asFile.canonicalFile) }
                val matched = all.filter { File(it[2]).canonicalFile in expectedFiles }
                check(selected.isNotEmpty() && sites(matched) == sites(selected)) {
                    "The focused test project and $module produced different mutation sites for the selected files"
                }
                logger.lifecycle("$module ($compiler) generated ${all.size} mutations, ${matched.size} in the selected sources")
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
            check(incomplete.isEmpty()) { "Self-mutations still open:\n${incomplete.joinToString("\n")}" }
            byFile.forEach { (file, mutations) ->
                logger.lifecycle("Tests killed all ${mutations.size} mutations in $file")
            }
        }
    }
}
