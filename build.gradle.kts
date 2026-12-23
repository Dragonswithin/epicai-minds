/* Build the Paper plugin against the public Core, Villagers and NavidromeCraft API jars.
 * scripts/run_gradle_serial.sh supplies the API paths and Core's Paper version.
 * Paper supplies Gson and loads the JDBC dependencies listed in plugin.yml.
 * The plugin jar is also a program: java -jar runs its main class, ai.epic.minds.tools.ToolMcp, which
 * connects an AI assistant to the running plugin. It uses the JDK alone, as Paper is not there then.
 * Offline checks enforce API usage and separation of plugin classes. checkSourceSizes only lists source
 * files over 800 lines, so that a change assesses a split.
 */
import java.io.File
import java.util.zip.ZipFile

plugins { java }

group = "ai.epic"
version = "0.2.0-SNAPSHOT"
val paperApiVersion = providers.gradleProperty("paperApiVersion").orNull
    ?: throw GradleException("Set -PpaperApiVersion to the exact reviewed Core Paper API coordinate.")
val epicAiCoreApiJar = providers.gradleProperty("epicAiCoreApiJar")
    .orElse(providers.environmentVariable("EPIC_AI_CORE_API_JAR")).orNull
    ?: throw GradleException("Set -PepicAiCoreApiJar=/absolute/path/to/epicai-core-api.jar.")
require(File(epicAiCoreApiJar).isAbsolute && file(epicAiCoreApiJar).isFile) {
    "epicAiCoreApiJar must identify an existing absolute API-only artifact."
}
val epicAiVillagersApiJar = providers.gradleProperty("epicAiVillagersApiJar")
    .orElse(providers.environmentVariable("EPIC_AI_VILLAGERS_API_JAR")).orNull
    ?: throw GradleException("Set EPIC_AI_VILLAGERS_API_JAR or -PepicAiVillagersApiJar to the exact reviewed Villagers 6.x API artifact.")
require(File(epicAiVillagersApiJar).isAbsolute && file(epicAiVillagersApiJar).isFile) {
    "epicAiVillagersApiJar must identify an existing absolute Villagers artifact."
}
val navidromeCraftApiJar = providers.gradleProperty("navidromeCraftApiJar")
    .orElse(providers.environmentVariable("NAVIDROMECRAFT_API_JAR")).orNull
    ?: throw GradleException("Set NAVIDROMECRAFT_API_JAR or -PnavidromeCraftApiJar to NavidromeCraft's API-only jar.")
require(File(navidromeCraftApiJar).isAbsolute && file(navidromeCraftApiJar).isFile) {
    "navidromeCraftApiJar must identify an existing absolute NavidromeCraft API artifact."
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    compileOnly(files(epicAiCoreApiJar))
    compileOnly(files(epicAiVillagersApiJar))
    compileOnly(files(navidromeCraftApiJar))
    // Reuse the previous plugin's JDBC infrastructure. Paper loads these exact
    // coordinates through plugin.yml; no driver/pool classes are shaded here.
    implementation("com.zaxxer:HikariCP:5.1.0")
    implementation("org.postgresql:postgresql:42.7.4")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.22.0")
    testImplementation("com.h2database:h2:2.3.232")
    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testImplementation(files(epicAiCoreApiJar))
    testImplementation(files(epicAiVillagersApiJar))
    testImplementation(files(navidromeCraftApiJar))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(25)
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}
tasks.test { useJUnitPlatform { excludeTags("postgres-live", "claude-live", "local-live") } }

tasks.jar {
    from("LICENSE") { into("META-INF") }
    manifest.attributes("Main-Class" to "ai.epic.minds.tools.ToolMcp")
}

tasks.processResources {
    val expansionProperties = mapOf("version" to project.version.toString())
    inputs.properties(expansionProperties)
    filesMatching("plugin.yml") { expand(expansionProperties) }
}

val checkSourceSizes = tasks.register("checkSourceSizes") {
    group = "verification"
    // 800 lines is a review point, not a cap: a file past it is listed so that the change assesses a
    // clean split, and it may stay larger when no clean seam exists.
    description = "Lists handwritten source and test files over 800 physical lines for a split review."
    val root = layout.projectDirectory.asFile
    val sources = fileTree(root) {
        include("src/**/*.java", "*.gradle.kts")
        exclude("**/build/**")
    }
    inputs.files(sources)
    doLast {
        val overLimit = sources.files.map { it to it.useLines { lines -> lines.count() } }
            .filter { (_, count) -> count > 800 }
        if (overLimit.isNotEmpty()) {
            logger.warn("Handwritten files past the 800-line review point (assess a split; keep it when no clean seam exists):\n"
                + overLimit.joinToString("\n") { (source, count) -> "${source.relativeTo(root)}: $count lines" })
        }
    }
}

val verifyEpicAiConsumerBoundary = tasks.register("verifyEpicAiConsumerBoundary") {
    group = "verification"
    description = "Proves EpicAI-Core and Villagers references and artifacts stay on their public APIs."
    dependsOn(tasks.jar)
    // Locals only: a task action may not capture the build script under the configuration cache.
    val root = layout.projectDirectory.asFile
    val coreApiJar = file(epicAiCoreApiJar)
    val musicApiJar = file(navidromeCraftApiJar)
    val sources = fileTree(root) {
        include("src/**/*.java")
        exclude("**/build/**")
    }
    val pluginJar = tasks.jar.flatMap { it.archiveFile }
    inputs.files(sources)
    inputs.file(coreApiJar)
    inputs.file(musicApiJar)
    inputs.file(pluginJar)
    doLast {
        val reference = Regex("""ai\.epic\.(core|villagers)(?:\.[A-Za-z_][A-Za-z0-9_]*)+""")
        val forbidden = sources.files.flatMap { source ->
            reference.findAll(source.readText()).mapNotNull { match ->
                val api = "ai.epic.${match.groupValues[1]}.api"
                if (match.value == api || match.value.startsWith("$api.")) null
                else "${source.relativeTo(root)}: ${match.value}"
            }.toList()
        }
        if (forbidden.isNotEmpty()) {
            throw GradleException("EpicAI-Minds may reference only ai.epic.core.api and ai.epic.villagers.api:\n"
                + forbidden.sorted().joinToString("\n"))
        }
        val musicReference = Regex("""io\.github\.dragonswithin\.navidromecraft(?:\.[A-Za-z_][A-Za-z0-9_]*)+""")
        val musicApi = "io.github.dragonswithin.navidromecraft.api"
        val beyondMusicApi = sources.files.flatMap { source ->
            musicReference.findAll(source.readText())
                .filter { it.value != musicApi && !it.value.startsWith("$musicApi.") }
                .map { "${source.relativeTo(root)}: ${it.value}" }.toList()
        }
        if (beyondMusicApi.isNotEmpty()) {
            throw GradleException("EpicAI-Minds may reference only $musicApi of NavidromeCraft:\n"
                + beyondMusicApi.sorted().joinToString("\n"))
        }
        ZipFile(musicApiJar).use { archive ->
            val beyond = archive.entries().asSequence().filter { !it.isDirectory }.map { it.name }
                .filter { it.endsWith(".class") && !it.startsWith("io/github/dragonswithin/navidromecraft/api/") }.toList()
            if (archive.getEntry("io/github/dragonswithin/navidromecraft/api/NavidromeCraftApi.class") == null) {
                throw GradleException("Expected the public NavidromeCraft API jar.")
            }
            if (beyond.isNotEmpty() || archive.getEntry("plugin.yml") != null) {
                throw GradleException("The NavidromeCraft artifact is not API-only:\n" + beyond.sorted().joinToString("\n"))
            }
        }
        ZipFile(coreApiJar).use { archive ->
            val runtime = archive.entries().asSequence().filter { !it.isDirectory }.map { it.name }
                .filter { it.startsWith("ai/epic/core/") && !it.startsWith("ai/epic/core/api/") }.toList()
            if (runtime.isNotEmpty()) {
                throw GradleException("The EpicAI-Core API artifact carries runtime classes:\n"
                    + runtime.sorted().joinToString("\n"))
            }
            if (archive.getEntry("ai/epic/core/api/EpicAiCoreApi.class") == null) {
                throw GradleException("The Core API artifact has no EpicAiCoreApi.class.")
            }
            if (archive.getEntry("plugin.yml") != null) {
                throw GradleException("The Core API artifact must not be a deployable Paper plugin.")
            }
        }
        ZipFile(pluginJar.get().asFile).use { archive ->
            val bundled = archive.entries().asSequence().map { it.name }
                .filter { it.startsWith("ai/epic/core/") || it.startsWith("ai/epic/villagers/")
                    || it.startsWith("io/github/dragonswithin/") }.toList()
            if (bundled.isNotEmpty()) {
                throw GradleException("The EpicAI-Minds jar bundles Core, Villagers or NavidromeCraft classes:\n"
                    + bundled.sorted().joinToString("\n"))
            }
        }
    }
}

tasks.check { dependsOn(checkSourceSizes, verifyEpicAiConsumerBoundary) }
tasks.assemble { dependsOn(verifyEpicAiConsumerBoundary) }
