plugins {
    `java-library`
    id("net.neoforged.moddev") version "2.0.148"
    idea
}

val mod_id: String by project
val mod_name: String by project
val mod_license: String by project
val mod_version: String by project
val mod_group_id: String by project
val minecraft_version: String by project
val minecraft_version_range: String by project
val neo_version: String by project
val neo_version_range: String by project
val fallacylib_version: String by project
val fallacylib_version_range: String by project

version = mod_version
group = mod_group_id

base {
    archivesName.set(mod_id)
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
    withSourcesJar()
}

repositories {
    mavenLocal {
        content {
            includeModule("dev.fallacy.lib", "fallacylib-$minecraft_version")
        }
    }
    mavenCentral()
}

dependencies {
    implementation("dev.fallacy.lib:fallacylib-$minecraft_version:$fallacylib_version")
    testRuntimeOnly("com.google.code.gson:gson:2.13.2")
}

// Opt-in graphical smoke drivers. Loaded into dev runs as part of the mod, never packaged into the release jar.
val smoke: SourceSet = sourceSets.create("smoke") {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
}

neoForge {
    version = neo_version

    runs {
        create("client") {
            client()
            // 仅开发运行：启用 FallacyLib UI 编辑器，Export 直接写回本项目资源目录。
            systemProperty("fallacylib.editor", "true")
            systemProperty("fallacylib.editor.exportRoot", file("src/main/resources").absolutePath)
            systemProperty("yangworldmap.smoke", providers.gradleProperty("ywmSmoke").getOrElse("false"))
            systemProperty("yangworldmap.smoke.output", layout.buildDirectory.file("client-smoke.txt").get().asFile.absolutePath)
            systemProperty("yangworldmap.worldSmoke", providers.gradleProperty("ywmWorldSmoke").getOrElse("false"))
            systemProperty("yangworldmap.fullscreenSmoke", providers.gradleProperty("ywmFullscreenSmoke").getOrElse("false"))
            systemProperty("yangworldmap.coldMapSmoke", providers.gradleProperty("ywmColdMapSmoke").getOrElse("false"))
            systemProperty("yangworldmap.worldSmoke.output", layout.buildDirectory.file("world-client-smoke.txt").get().asFile.absolutePath)
        }
        create("server") {
            server()
            programArgument("--nogui")
        }
        configureEach {
            logLevel = org.slf4j.event.Level.INFO
        }
    }

    mods {
        create(mod_id) {
            sourceSet(sourceSets.main.get())
            // Development runs only: the jar task packages main alone.
            sourceSet(smoke)
        }
    }
}

val generateModMetadata by tasks.registering(ProcessResources::class) {
    val replaceProperties = mapOf(
        "minecraft_version_range" to minecraft_version_range,
        "neo_version_range" to neo_version_range,
        "fallacylib_version_range" to fallacylib_version_range,
        "mod_id" to mod_id,
        "mod_name" to mod_name,
        "mod_license" to mod_license,
        "mod_version" to mod_version
    )
    inputs.properties(replaceProperties)
    expand(replaceProperties)
    from("src/main/templates")
    into(layout.buildDirectory.dir("generated/sources/modMetadata"))
}

sourceSets.main {
    resources.srcDir(generateModMetadata)
}
sourceSets.test {
    compileClasspath += sourceSets.main.get().compileClasspath
}
neoForge.ideSyncTask(generateModMetadata)

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

val verifyCore by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks profile isolation, atomic recovery, import safety and policy precedence."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("moe.liar.yangworldmap.CoreVerification")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
tasks.check { dependsOn(verifyCore) }
tasks.test { failOnNoDiscoveredTests.set(false) }

val verifyWaypointValidation by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("moe.liar.yangworldmap.storage.WaypointValidationVerification")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
val verifyTrackRetry by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("moe.liar.yangworldmap.TrackRetryVerification")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
tasks.check { dependsOn(verifyWaypointValidation, verifyTrackRetry) }

val verifyUi by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Validates FallacyLib themes, styles, layout resources and binding schemas without a display."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath + sourceSets.main.get().compileClasspath +
        fileTree(layout.buildDirectory.dir("moddev/artifacts")) { include("*-client-extra-aka-minecraft-resources.jar") }
    mainClass.set("moe.liar.yangworldmap.UiResourceVerification")
    workingDir = projectDir
    jvmArgs("-Djava.awt.headless=true")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
tasks.check { dependsOn(verifyUi) }
val verifyClientContracts by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks client configuration, protocol and rendering logic without a display."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath + sourceSets.main.get().compileClasspath +
        fileTree(layout.buildDirectory.dir("moddev/artifacts")) { include("*-client-extra-aka-minecraft-resources.jar") }
    mainClass.set("moe.liar.yangworldmap.ClientContractVerification")
    workingDir = projectDir
    jvmArgs("-Djava.awt.headless=true")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
tasks.check { dependsOn(verifyClientContracts) }
// The checks are main-class verifiers, not JUnit tests; make `test` run them instead of passing vacuously.
tasks.test { dependsOn(verifyCore, verifyWaypointValidation, verifyTrackRetry, verifyUi, verifyClientContracts) }

val graphicalSmokeRequested = providers.gradleProperty("ywmSmoke").map(String::toBoolean).getOrElse(false)
val worldSmokeRequested = providers.gradleProperty("ywmWorldSmoke").map(String::toBoolean).getOrElse(false)
val graphicalSmokeResult = layout.buildDirectory.file(if (worldSmokeRequested) "world-client-smoke.txt" else "client-smoke.txt").get().asFile
tasks.named("runClient") {
    if (graphicalSmokeRequested || worldSmokeRequested) {
        notCompatibleWithConfigurationCache("Opt-in graphical smoke verifies a report produced by the interactive client process")
        doFirst { graphicalSmokeResult.delete() }
        doLast {
            check(graphicalSmokeResult.isFile && graphicalSmokeResult.readLines().lastOrNull() == "PASS") {
                "Graphical client verification failed or did not finish: $graphicalSmokeResult"
            }
        }
    }
}
