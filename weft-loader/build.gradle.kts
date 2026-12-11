import dev.weft.build.GenerateLauncherProfiles
import dev.weft.build.RunMinecraftClient
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.jvm.application.tasks.CreateStartScripts
import java.security.MessageDigest
import java.util.HexFormat
import javax.inject.Inject

plugins {
    `java-library`
    `maven-publish`
}

val devExampleMod by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

// The checker runs without Minecraft's libraries. Keep its Gson out of the launcher runtime/POM.
val checkRuntime by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

// Take the binary contracts and the dependency-free version engine, not Fabric's runtime/launcher.
val fabricReference by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
val fabricReferenceJar = fabricReference.elements.map { it.single().asFile }
val fabricReferenceSha256 = "d0c5a082e07410aaff9de7ab196aa6b4236002870f9ba3ad5c1260fcce5110ad"
abstract class FabricArchives {
    @get:Inject abstract val operations: ArchiveOperations
}
val fabricArchives = objects.newInstance<FabricArchives>().operations
val fabricFixture = sourceSets.create("fabricFixture")

dependencies {
    implementation(project(":weft-bootstrap"))
    // Minecraft already provides Gson in both launchers and in runClient.
    compileOnly(libs.gson)
    checkRuntime(libs.gson)
    implementation(libs.mixin)
    implementation(libs.bundles.asm)
    fabricReference("net.fabricmc:fabric-loader:0.20.1")
    compileOnly(files(fabricReferenceJar))
    devExampleMod(project(":example-mod"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.gson)
    testCompileOnly(files(fabricReferenceJar))
    testRuntimeOnly(libs.junit.launcher)
    add(fabricFixture.compileOnlyConfigurationName, files(fabricReferenceJar))
}

// Targets use Minecraft's shipped names and descriptors; there is no refmap or annotation processor.
tasks.compileJava { options.compilerArgs.addAll(listOf("-proc:none", "-Xlint:deprecation")) }

val mcVersion = providers.gradleProperty("minecraftVersion").get()
val javaMajor = providers.gradleProperty("minecraftJavaMajor").get().toInt()
val weftVersion = version.toString()
val clientMain = "dev.weft.loader.launch.WeftClient"
val versionId = "weft-loader-$weftVersion-$mcVersion"

val buildInfoDirectory = layout.buildDirectory.dir("generated/weftBuildInfo")
val generateBuildInfo by tasks.registering {
    val bytes = "weftVersion=$weftVersion\nminecraftVersion=$mcVersion\n"
    inputs.property("buildInfo", bytes)
    outputs.dir(buildInfoDirectory)
    val output = buildInfoDirectory.map { it.file("dev/weft/loader/build.properties") }
    doLast {
        val file = output.get().asFile
        file.parentFile.mkdirs()
        file.writeText(bytes, Charsets.UTF_8)
    }
}
tasks.processResources {
    from(generateBuildInfo)
    inputs.file(fabricReferenceJar)
    inputs.property("fabricReferenceSha256", fabricReferenceSha256)
    from(fabricReferenceJar.map(fabricArchives::zipTree)) {
        include("net/fabricmc/api/**", "net/fabricmc/loader/api/**",
            "net/fabricmc/loader/impl/util/version/**", "net/fabricmc/loader/util/version/**", "LICENSE_fabric-loader",
            "META-INF/jars/mixinextras-fabric-0.5.5.jar")
    }
    doFirst {
        val digest = MessageDigest.getInstance("SHA-256").digest(fabricReferenceJar.get().readBytes())
        check(HexFormat.of().formatHex(digest) == fabricReferenceSha256) { "Incorrect Fabric Loader reference JAR SHA-256" }
    }
}

val runtime = configurations.runtimeClasspath.get()
val supportArtifacts = runtime.incoming.artifactView {
    componentFilter { it is ModuleComponentIdentifier }
}.artifacts
val supportCoordinates = supportArtifacts.resolvedArtifacts.map { artifacts ->
    artifacts.map { artifact ->
        val id = artifact.id.componentIdentifier as ModuleComponentIdentifier
        "${id.group}:${id.module}:${id.version}"
    }.distinct().sorted()
}

val loaderJar = tasks.jar.flatMap { it.archiveFile }
tasks.register<Sync>("stageServerRuntime") {
    group = "distribution"
    description = "Stages Weft and its runtime libraries for an extracted Minecraft dedicated server."
    from(loaderJar, runtime)
    into(layout.buildDirectory.dir("server-runtime"))
}

val checkClasspath = files(loaderJar, runtime, checkRuntime)
val checkScripts by tasks.registering(CreateStartScripts::class) {
    applicationName = "weft-check"
    mainClass.set("dev.weft.loader.launch.WeftCheck")
    outputDir = layout.buildDirectory.dir("weft-check-scripts").get().asFile
    classpath = checkClasspath
}
val modCheckDistribution by tasks.registering(Zip::class) {
    group = "distribution"
    description = "Packages the standalone modpack checker for Windows, macOS and Linux."
    archiveBaseName.set("weft-check")
    archiveVersion.set(weftVersion)
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    into("weft-check-$weftVersion") {
        from(rootProject.layout.projectDirectory.file("LICENSE"))
        from("src/checkDistribution")
        from(checkClasspath) { into("lib") }
        from(checkScripts) {
            into("bin")
            filePermissions { unix("rwxr-xr-x") }
        }
    }
}
tasks.assemble { dependsOn(modCheckDistribution) }

val launcherDir = rootProject.layout.buildDirectory.dir("launcher")
tasks.register<GenerateLauncherProfiles>("generateLauncherProfiles") {
    group = "distribution"
    description = "Generates the Vanilla version profile and the importable Prism component."
    loaderVersion.set(weftVersion)
    minecraftVersion.set(mcVersion)
    minecraftReleaseTime.set(providers.gradleProperty("minecraftReleaseTime"))
    mainClass.set(clientMain)
    weftCoordinates.set(listOf("${project.group}:weft-loader:$weftVersion", "${project.group}:weft-bootstrap:$weftVersion"))
    supportLibraries.set(supportCoordinates)
    libraryFiles.from(loaderJar, runtime)
    repositoryUrl.set(providers.gradleProperty("weftMavenRepoUrl")
        .orElse(providers.environmentVariable("WEFT_MAVEN_REPO_URL")))
    vanillaFile.set(launcherDir.map { it.file("vanilla/$versionId.json") })
    prismFile.set(launcherDir.map { it.file("prism/dev.weft.loader.json") })
}

val exampleJar = devExampleMod.elements.map { it.single().asFile }
val fabricFixtureJar by tasks.registering(Jar::class) {
    archiveClassifier.set("fabric-fixture")
    destinationDirectory.set(layout.buildDirectory.dir("fixtures"))
    from(fabricFixture.output)
}
tasks.test {
    // Exercise the packaged loader even when Mixin's legacy service providers are earlier on the classpath.
    val launchClasspath = files(runtime, loaderJar, configurations.testRuntimeClasspath)
    inputs.files(launchClasspath)
    inputs.files(devExampleMod)
    inputs.files(fabricFixtureJar)
    val checkerZip = modCheckDistribution.flatMap { it.archiveFile }
    inputs.file(checkerZip)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dweft.test.exampleJar=${exampleJar.get()}", "-Dweft.test.launchClasspath=${launchClasspath.asPath}",
            "-Dweft.test.fabricFixtureJar=${fabricFixtureJar.get().archiveFile.get().asFile}",
            "-Dweft.test.checkDistribution=${checkerZip.get().asFile}")
    })
}

val launcher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(javaMajor)) }
tasks.register<RunMinecraftClient>("runPackagedClient") {
    group = "application"
    description = "Downloads the official Minecraft client and starts it through Weft with a local test identity."
    javaLauncher.set(launcher)
    expectedJavaMajor.set(javaMajor)
    minecraftVersion.set(mcVersion)
    loaderVersion.set(weftVersion)
    mainClass.set(clientMain)
    bootstrapClasspath.from(loaderJar, runtime)
    dependsOn(":example-mod:jar")
    exampleMod.fileProvider(exampleJar)
    cacheDirectory.set(rootProject.layout.projectDirectory.dir(".gradle/weft/minecraft"))
    gameDirectory.set(rootProject.layout.projectDirectory.dir("run/client"))
    offline.set(gradle.startParameter.isOffline)
}
