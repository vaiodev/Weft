plugins { base }

val weftVersion = providers.gradleProperty("weftVersion").get()
require(weftVersion.matches(Regex("[0-9][A-Za-z0-9._+-]*")) && !weftVersion.endsWith("-SNAPSHOT")) {
    "weftVersion must be a fixed Maven version (no -SNAPSHOT versions)."
}
val javaMajor = providers.gradleProperty("minecraftJavaMajor").get().toInt()
val licenseFile = layout.projectDirectory.file("LICENSE")

allprojects {
    group = "dev.weft"
    version = weftVersion
}

subprojects {
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    tasks.withType<Jar>().configureEach { from(licenseFile) { into("META-INF") } }
    pluginManager.withPlugin("java") {
        if (!pluginManager.hasPlugin("dev.weft.shuttle")) {
            extensions.configure<JavaPluginExtension> {
                toolchain.languageVersion.set(JavaLanguageVersion.of(javaMajor))
            }
            tasks.withType<JavaCompile>().configureEach {
                options.encoding = "UTF-8"
                options.release.set(javaMajor)
            }
        }
        tasks.withType<Test>().configureEach { useJUnitPlatform() }
    }
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            substitute(module("dev.weft:weft-loader:$weftVersion")).using(project(":weft-loader"))
            substitute(module("dev.weft:weft-bootstrap:$weftVersion")).using(project(":weft-bootstrap"))
            substitute(module("dev.weft:weft-api:$weftVersion")).using(project(":weft-api"))
        }
    }
}

fun setting(property: String, environment: String) =
    providers.gradleProperty(property).orElse(providers.environmentVariable(environment))

val publishUrl = setting("weftMavenPublishUrl", "WEFT_MAVEN_PUBLISH_URL")
val publishUser = setting("weftMavenUsername", "WEFT_MAVEN_USERNAME")
val publishPassword = setting("weftMavenPassword", "WEFT_MAVEN_PASSWORD")
val testRepo = layout.buildDirectory.dir("maven")

configure(listOf(project(":weft-bootstrap"), project(":weft-api"), project(":weft-loader"))) {
    pluginManager.withPlugin("java-library") {
        extensions.configure<JavaPluginExtension> { withSourcesJar() }
    }
    pluginManager.withPlugin("maven-publish") {
        extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("mavenJava") {
                from(components["java"])
                pom.licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                        distribution.set("repo")
                    }
                }
            }
            repositories {
                maven {
                    name = "LauncherTest"
                    url = testRepo.get().asFile.toURI()
                }
                publishUrl.orNull?.let { remote ->
                    maven {
                        name = "Weft"
                        url = uri(remote)
                        require(url.scheme == "https" && url.host != null && url.userInfo == null) {
                            "weftMavenPublishUrl must be an HTTPS repository URL without credentials."
                        }
                        val user = publishUser.orNull
                        val secret = publishPassword.orNull
                        require((user == null) == (secret == null)) {
                            "Set both the Maven username and password, or neither."
                        }
                        if (user != null) {
                            credentials {
                                username = user
                                password = secret
                            }
                        }
                    }
                }
            }
        }
    }
}

val shuttle = gradle.includedBuild("shuttle")
tasks.named("check") { dependsOn(subprojects.map { "${it.path}:check" }, shuttle.task(":check")) }
tasks.named("assemble") { dependsOn(subprojects.map { "${it.path}:assemble" }, shuttle.task(":assemble")) }

tasks.register("publishLauncherTest") {
    group = "publishing"
    description = "Publishes Weft, Shuttle and the plugin marker to build/maven and builds the example JAR."
    dependsOn(":weft-loader:publishAllPublicationsToLauncherTestRepository",
        ":weft-bootstrap:publishAllPublicationsToLauncherTestRepository",
        ":weft-api:publishAllPublicationsToLauncherTestRepository", ":example-mod:jar",
        shuttle.task(":publishAllPublicationsToLauncherTestRepository"))
}

tasks.register<Zip>("sourceDistribution") {
    group = "distribution"
    description = "Archives the Weft source checkout and both Gradle wrappers, without game files or local build outputs."
    archiveBaseName.set("weft")
    archiveVersion.set(weftVersion)
    archiveClassifier.set("source")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    includeEmptyDirs = false
    from(layout.projectDirectory) {
        into("weft-$weftVersion")
        include(".gitignore", ".gitattributes", "LICENSE", "README.md", "*.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat", "gradle/**")
        include("docs/**", "tools/*.py", "tools/*.json")
        val projects = listOf("buildSrc", "shuttle", "weft-bootstrap", "weft-loader", "weft-api", "weft-api-testmod", "example-mod", "weft-example-mod")
        for (projectDir in projects) {
            include("$projectDir/*.gradle.kts", "$projectDir/gradle.properties", "$projectDir/*.md", "$projectDir/src/**")
        }
        include("weft-api/*/build.gradle.kts", "weft-api/*/src/**")
        include("weft-example-mod/.gitignore", "weft-example-mod/gradlew", "weft-example-mod/gradlew.bat", "weft-example-mod/gradle/**")
        eachFile { if (name == "gradlew") permissions { unix("rwxr-xr-x") } }
    }
}
