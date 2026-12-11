import java.util.Properties

plugins {
    `java-gradle-plugin`
    `maven-publish`
}

val weftProperties = providers.fileContents(layout.projectDirectory.file("../gradle.properties")).asText
group = "dev.weft"
version = Properties().apply { load(weftProperties.get().reader()) }.getProperty("weftVersion")

repositories { mavenCentral() }

dependencies {
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("org.ow2.asm:asm:9.9")
    testImplementation(platform("org.junit:junit-bom:5.14.1"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java { withSourcesJar() }

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
}
tasks.withType<Test>().configureEach { useJUnitPlatform() }
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
val licenseFile = layout.projectDirectory.file("../LICENSE")
tasks.withType<Jar>().configureEach { from(licenseFile) { into("META-INF") } }

gradlePlugin {
    plugins {
        create("shuttle") {
            id = "dev.weft.shuttle"
            implementationClass = "dev.weft.shuttle.ShuttlePlugin"
            displayName = "Weft Shuttle"
            description = "Build and run Weft mods against unobfuscated Minecraft."
        }
    }
}

fun setting(property: String, environment: String) =
    providers.gradleProperty(property).orElse(providers.environmentVariable(environment))

publishing.publications.withType<MavenPublication>().configureEach {
    pom.licenses {
        license {
            name.set("Apache License, Version 2.0")
            url.set("https://www.apache.org/licenses/LICENSE-2.0")
            distribution.set("repo")
        }
    }
}

publishing.repositories {
    maven {
        name = "LauncherTest"
        url = layout.projectDirectory.dir("../build/maven").asFile.toURI()
    }
    setting("weftMavenPublishUrl", "WEFT_MAVEN_PUBLISH_URL").orNull?.let { remote ->
        maven {
            name = "Weft"
            url = uri(remote)
            require(url.scheme == "https" && url.host != null && url.userInfo == null) {
                "weftMavenPublishUrl must be an HTTPS repository URL without credentials."
            }
            val user = setting("weftMavenUsername", "WEFT_MAVEN_USERNAME").orNull
            val secret = setting("weftMavenPassword", "WEFT_MAVEN_PASSWORD").orNull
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
