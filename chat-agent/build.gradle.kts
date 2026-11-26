import java.net.URI
import java.security.MessageDigest
import java.time.LocalDate

plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        optIn.addAll(
            "kotlin.uuid.ExperimentalUuidApi",
            "kotlin.io.encoding.ExperimentalEncodingApi",
            "kotlin.time.ExperimentalTime",
        )
    }
}

application {
    mainClass.set("id.homebase.agent.MainKt")
}

dependencies {
    implementation(project(":homebase-api"))
    implementation(project(":homebase-chat"))
    implementation(libs.ktor.client.core)
    implementation(libs.mcp.kotlin.sdk.server)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.kermit)
    implementation(libs.webrtc.java)
    implementation(libs.onnxruntime)
    runtimeOnly(libs.slf4j.nop)
    implementation(libs.kotlinx.io.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlin.testJunit)
}

val gitSha = providers.exec {
    commandLine("git", "-C", rootDir.absolutePath, "rev-parse", "--short", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }

tasks.processResources {
    val sha = gitSha.get()
    val date = LocalDate.now().toString()
    inputs.property("sha", sha)
    inputs.property("date", date)
    filesMatching("chat-agent-version.properties") { expand("sha" to sha, "date" to date) }
}

// KMP jvm variants resolve to several platform-specific copies of the same jar.
tasks.withType<AbstractCopyTask>().configureEach { duplicatesStrategy = DuplicatesStrategy.EXCLUDE }

// Headless CLI: no UI, media playback, desktop notifications or PDF rendering runs here. The jar list is proven by trimmedTest + the smoke in README.
val unusedJarPatterns = listOf(
    "^(?!runtime-desktop-).*-desktop-\\d", "^skiko-", "^coil-", "^multiplatform-markdown-renderer", "^reorderable-", "^filekit-", "^vlcj", "^dbus-java",
    "^nucleus\\.", "^kmpnotifier-", "^koin-compose", "^image-editor-ui", "^kotlinx-coroutines-swing", "^jbr-api", "^pdfbox", "^fontbox",
    "^jna-platform", "^sqlite-jdbc", "^sqlite-driver", "^jdbc-driver", "^sqldelight", "^jna-\\d", "^homebase-notifshared",
    "^onnxruntime-\\d", // replaced by slimOrtJar
)

val chatJarName = "homebase-chat-jvm.jar"

val slimChatJar = tasks.register<Jar>("slimChatJar") {
    archiveFileName.set(chatJarName)
    destinationDirectory.set(layout.buildDirectory.dir("slim"))
    val chat = chatJarName
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name == chat }.map { zipTree(it) } }) { exclude("ffmpeg/**") }
}

// onnxruntime without its Windows dll and macOS debug symbols; the Linux x64/aarch64 and macOS arm64 natives stay.
val slimOrtJar = tasks.register<Jar>("slimOrtJar") {
    archiveFileName.set("onnxruntime-slim.jar")
    destinationDirectory.set(layout.buildDirectory.dir("slim"))
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.matches(Regex("^onnxruntime-\\d.*\\.jar$")) }.map { zipTree(it) } }) {
        exclude("ai/onnxruntime/native/win-x64/**", "**/*.dSYM/**")
    }
}

// Call turn detection models (README Call loop): fetched at build time, checked against the pinned sha256, shipped in the tarball's models/.
val turnModels = mapOf(
    "silero_vad.onnx" to listOf( // MIT, silero-vad v6.2.3
        "https://raw.githubusercontent.com/snakers4/silero-vad/v6.2.3/src/silero_vad/data/silero_vad.onnx",
        "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3",
    ),
    "smart-turn-v3.2-cpu.onnx" to listOf( // BSD-2-Clause, pipecat-ai/smart-turn-v3 int8
        "https://huggingface.co/pipecat-ai/smart-turn-v3/resolve/f766f81d3cfdf7737ac64aad813d91bbfd56bf93/smart-turn-v3.2-cpu.onnx",
        "2bb026316b14a660486a75b1733cd3fbab8c2fd0314dc9af7be49f8cca967e4f",
    ),
)

val fetchTurnModels = tasks.register("fetchTurnModels") {
    val dir = layout.buildDirectory.dir("models")
    val models = turnModels
    inputs.property("models", models)
    outputs.dir(dir)
    doLast {
        val out = dir.get().asFile.apply { mkdirs() }
        for ((name, source) in models) {
            val (url, sha) = source
            val file = File(out, name)
            fun digest() = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            if (file.isFile && digest() == sha) continue
            URI(url).toURL().openStream().use { input -> file.outputStream().use { input.copyTo(it) } }
            val got = digest()
            if (got != sha) {
                file.delete()
                error("$name: sha256 $got does not match the pinned $sha")
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(fetchTurnModels)
    systemProperty("chat-agent.test-models", layout.buildDirectory.dir("models").get().asFile.path)
}

fun trimmed(files: FileCollection, patterns: List<String>, chat: String): FileCollection {
    val regexes = patterns.map { Regex(it) }
    return files.filter { f -> regexes.none { it.containsMatchIn(f.name) } && f.name != chat }
}

tasks.startScripts {
    classpath = trimmed(files(tasks.jar) + configurations.runtimeClasspath.get(), unusedJarPatterns, chatJarName) + files(slimChatJar, slimOrtJar)
}

listOf(tasks.installDist, tasks.distTar).forEach { task ->
    task.configure {
        val regexes = unusedJarPatterns.map { Regex(it) }
        val chat = chatJarName
        exclude { it.name.endsWith(".jar") && (regexes.any { r -> r.containsMatchIn(it.name) } || (it.name == chat && !it.file.path.contains("/build/slim/"))) }
    }
}
distributions.main {
    contents {
        from(slimChatJar) { into("lib") }
        from(slimOrtJar) { into("lib") }
        from(fetchTurnModels) { into("models") }
        from("scripts") { into("scripts") }
        from("deploy") { into("deploy") }
        from("README.md")
    }
}

tasks.distTar {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
}

tasks.register<Test>("trimmedTest") {
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = trimmed(sourceSets.test.get().runtimeClasspath, unusedJarPatterns, chatJarName) + files(slimChatJar, slimOrtJar)
}
