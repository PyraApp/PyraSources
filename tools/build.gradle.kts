import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.net.URLClassLoader
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.Properties
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.gradle.api.attributes.Usage

plugins { java }
repositories { google(); mavenCentral() }

val apiVersion = 3
val rawRoot = "https://raw.githubusercontent.com/PyraApp/PyraSources/main/"
val root = file("..").canonicalFile

/** One folder is one source. Nothing outside the folder belongs to it. */
class SourceFolder(val dir: File) {
    val meta = JsonSlurper().parse(dir.resolve("source.json")) as Map<*, *>
    val id = meta["id"].toString()
    val pkg = id.replace('-', '_').let { if (it.first().isDigit()) "s$it" else it }
    val code = dir.listFiles().orEmpty().filter { it.extension == "kt" }.sortedBy { it.name }
    val path = dir.relativeTo(root).invariantSeparatorsPath
}

/** The repository reads as section, language, site: "Manga Sources/Ar Sources/mangatek". */
val sections = mapOf("Manga Sources" to "manga", "Anime Sources" to "anime", "Novel Sources" to "novel")
fun File.folders() = listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.sortedBy(File::getName)
val folders = sections.flatMap { (section, kind) ->
    root.resolve(section).folders().flatMap { language ->
        language.folders().map { dir ->
            require(dir.resolve("source.json").isFile) { "${dir.relativeTo(root)} has no source.json" }
            SourceFolder(dir).also { folder ->
                require(dir.name == folder.id) { "${folder.path} is named ${folder.id} in source.json" }
                require((folder.meta["kind"] ?: "manga") == kind) { "${folder.path} is in the wrong section" }
                val languages = (folder.meta["sources"] as List<*>).flatMap { ((it as Map<*, *>)["lang"] as List<*>) }.map { it.toString().substringBefore('-') }.toSet()
                val expected = if (languages.size > 1) "Multi Sources" else languages.single().replaceFirstChar(Char::uppercase) + " Sources"
                require(language.name == expected) { "${folder.path} belongs in $section/$expected" }
            }
        }
    }
}
require(folders.map { it.id }.distinct().size == folders.size) { "Two folders use the same source id" }

val kotlinCompiler by configurations.creating
val libraries by configurations.creating { attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME)) }
val testLibraries by configurations.creating {
    extendsFrom(libraries)
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
}
dependencies {
    kotlinCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.21")
    libraries("org.jetbrains.kotlin:kotlin-stdlib:2.4.21")
    libraries("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0")
    libraries("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.12.0")
    libraries("com.squareup.okhttp3:okhttp:5.5.1")
    libraries("org.jsoup:jsoup:1.24.1")
    testLibraries("junit:junit:4.13.2")
}

fun kotlinc(name: String, inputs: () -> List<File>, output: String, vararg after: Any, classpath: () -> String) =
    tasks.register<JavaExec>(name) {
        dependsOn(*after)
        val out = layout.buildDirectory.dir(output).get().asFile
        this.inputs.files(inputs())
        outputs.dir(out)
        this.classpath = kotlinCompiler
        mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
        doFirst {
            delete(out)
            args = listOf("-no-stdlib", "-no-reflect", "-jvm-target", "17", "-language-version", "2.2", "-api-version", "2.2",
                "-module-name", name, "-classpath", classpath(), "-d", out.absolutePath) + inputs().map { it.absolutePath }
        }
    }
val out = layout.buildDirectory.get().asFile
fun kt(dir: String) = fileTree(dir) { include("**/*.kt") }.files.sorted()

val compileApi = kotlinc("compileApi", { kt("api/src") }, "api") { libraries.asPath }
val compileSources = kotlinc("compileSources", { folders.flatMap { it.code } }, "sources", compileApi) {
    files(out.resolve("api"), libraries).asPath
}
val compileChecks = kotlinc("compileChecks", {
    kt("testkit") + folders.flatMap { it.dir.resolve("tests").listFiles().orEmpty().filter { file -> file.extension == "kt" } }
}, "checks", compileSources) { files(out.resolve("api"), out.resolve("sources"), testLibraries).asPath }

val entries by tasks.registering {
    val file = out.resolve("entries/entries.txt")
    inputs.property("folders", folders.map { it.pkg })
    outputs.file(file)
    doLast { file.apply { parentFile.mkdirs() }.writeText(folders.joinToString("\n") { "com.pyramanga.sources.${it.pkg}.Entry" }) }
}
val runtime = files(out.resolve("api"), out.resolve("sources"), out.resolve("checks"), out.resolve("entries"), testLibraries)
tasks.named<Test>("test") {
    dependsOn(compileChecks, entries)
    testClassesDirs = files(out.resolve("checks"))
    classpath = runtime + files(folders.map { it.dir.resolve("tests") })
    useJUnit()
}

/** Live journey through the public sites: gradlew audit -Pids=mangatek,teamx */
tasks.register<JavaExec>("audit") {
    dependsOn(compileChecks, entries)
    classpath = runtime
    mainClass.set("com.pyramanga.testkit.AuditKt")
    args(providers.gradleProperty("ids").orNull.orEmpty().split(",").filter(String::isNotBlank) +
        if (providers.gradleProperty("redesign").isPresent) listOf("--redesign") else emptyList())
}

/** Each source becomes its own package, so updating one never touches another. */
tasks.register("publish") {
    dependsOn(tasks.named("test"))
    doLast {
        val properties = Properties().apply { file("local.properties").takeIf(File::isFile)?.inputStream()?.use(::load) }
        val sdk = file(properties.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: error("Set ANDROID_HOME or sdk.dir in tools/local.properties"))
        val d8 = sdk.resolve("build-tools").listFiles().orEmpty().filter { it.resolve("lib/d8.jar").isFile }.maxBy { it.name }.resolve("lib/d8.jar")
        val android = sdk.resolve("platforms").listFiles().orEmpty().filter { it.resolve("android.jar").isFile }.maxBy { it.name }.resolve("android.jar")
        val loader = URLClassLoader(arrayOf(d8.toURI().toURL()), ClassLoader.getPlatformClassLoader())
        val dexer = loader.loadClass("com.android.tools.r8.D8").getMethod("main", Array<String>::class.java)
        val packages = folders.map { folder ->
            val prefix = out.resolve("sources/com/pyramanga/sources/${folder.pkg}")
            val classes = prefix.walkTopDown().filter { it.extension == "class" }.sorted().toList()
            check(classes.any { it.name == "Entry.class" }) { "${folder.path} has no Entry" }
            folder.code.forEach { file ->
                Regex("com\\.pyramanga\\.sources\\.(\\w+)").findAll(file.readText()).forEach {
                    check(it.groupValues[1] == folder.pkg) { "${file.name} uses another source: ${it.value}" }
                }
            }
            val dex = out.resolve("dex/${folder.id}").apply { deleteRecursively(); mkdirs() }
            dexer.invoke(null, (listOf("--release", "--min-api", "26", "--lib", android.path) +
                (listOf(out.resolve("api")) + libraries.files).flatMap { listOf("--classpath", it.path) } +
                listOf("--output", dex.path) + classes.map { it.path }).toTypedArray())
            val bytes = dex.resolve("classes.dex").readBytes()
            val archive = folder.dir.resolve("package.zip")
            // Stored bytes with a fixed date give the same checksum on every machine.
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex").apply {
                    method = ZipEntry.STORED; size = bytes.size.toLong(); compressedSize = size
                    crc = CRC32().apply { update(bytes) }.value; setTimeLocal(LocalDateTime.of(1980, 1, 1, 0, 0))
                })
                zip.write(bytes); zip.closeEntry()
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(archive.readBytes()).joinToString("") { "%02x".format(it) }
            val address = rawRoot + folder.path.replace(" ", "%20")
            val logo = if (folder.dir.resolve("logo.png").isFile) "$address/logo.png" else folder.meta["logoUrl"]
            linkedMapOf("id" to folder.id, "name" to folder.meta["name"], "kind" to folder.meta["kind"], "baseUrl" to folder.meta["baseUrl"],
                "logoUrl" to logo, "version" to folder.meta["version"], "sources" to folder.meta["sources"],
                "url" to "$address/package.zip", "sha256" to digest, "size" to archive.length(), "entry" to "com.pyramanga.sources.${folder.pkg}.Entry")
        }
        val plugins = root.resolve("Plugins").listFiles().orEmpty().mapNotNull { it.resolve("plugin.json").takeIf(File::isFile) }
            .map { JsonSlurper().parse(it) }
        root.resolve("index.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(linkedMapOf(
            "apiVersion" to apiVersion, "packages" to packages, "plugins" to plugins))) + "\n")
        println("${packages.size} packages, ${packages.sumOf { (it["size"] as Long) } / 1024} KB")
    }
}
