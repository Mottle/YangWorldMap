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
            includeModule("dev.fallacy.lib", "fallacylib")
        }
    }
    mavenCentral()
}

dependencies {
    implementation("dev.fallacy.lib:fallacylib:$fallacylib_version")
}

neoForge {
    version = neo_version

    runs {
        create("client") {
            client()
            // 仅开发运行：启用 FallacyLib UI 编辑器，Export 直接写回本项目资源目录。
            systemProperty("fallacylib.editor", "true")
            systemProperty("fallacylib.editor.exportRoot", file("src/main/resources").absolutePath)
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
neoForge.ideSyncTask(generateModMetadata)

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
