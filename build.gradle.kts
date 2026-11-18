import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "2.4.10"
    id("net.fabricmc.fabric-loom") version "1.19-SNAPSHOT"
    id("maven-publish")
}

version = project.property("mod_version") as String
group = project.property("maven_group") as String

base {
    archivesName.set(project.property("archives_base_name") as String)
}

val targetJavaVersion = 25
java {
    toolchain.languageVersion = JavaLanguageVersion.of(targetJavaVersion)
    // 保留 sourcesJar 时，Loom 会把它接到 RemapSourcesJar，并让 build 依赖它。
    // 删掉 withSourcesJar() 后不再生成源码 jar。
    withSourcesJar()
}

loom {
    splitEnvironmentSourceSets()
    accessWidenerPath = file("src/main/resources/notenoughbandwidth.accesswidener")

    mods {
        register("notenoughbandwidth") {
            sourceSet("main")
            sourceSet("client")
        }
    }

    runs.named("client").configure {
        runDirectory.set(file("run-client"))
        programArguments.addAll(
            "--username",
            "DevPlayer",
            "--uuid",
            "1-0-1-0-1",
            "--width",
            "2880",
            "--height",
            "1920"
        )
    }

    runs.named("server").configure {
        runDirectory.set(file("run-server"))
    }
}


repositories {
    mavenCentral()
}

dependencies {
    // 版本写在 gradle.properties。
    minecraft("com.mojang:minecraft:${project.property("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${project.property("loader_version")}")
    implementation("net.fabricmc:fabric-language-kotlin:${project.property("kotlin_loader_version")}")

    implementation("net.fabricmc.fabric-api:fabric-api:${project.property("fabric_version")}")

    // fabric-language-kotlin 已在运行时带上同版本协程，这里只给编译用。
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("com.github.luben:zstd-jni:1.5.7-28")
    include("com.github.luben:zstd-jni:1.5.7-28")

    // 单元测试只在 test 源集里编译，不进发布 jar。
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("minecraft_version", project.property("minecraft_version"))
    inputs.property("loader_version", project.property("loader_version"))
    filteringCharset = "UTF-8"

    filesMatching("fabric.mod.json") {
        expand(
            "version" to project.version,
            "minecraft_version" to project.property("minecraft_version")!!,
            "loader_version" to project.property("loader_version")!!,
            "kotlin_loader_version" to project.property("kotlin_loader_version")!!
        )
    }
}

tasks.withType<JavaCompile>().configureEach {
    // 源码按 UTF-8 编译，不跟随系统默认编码。
    options.encoding = "UTF-8"
    options.release.set(targetJavaVersion)
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(targetJavaVersion.toString()))
}

tasks.jar {
    from("LICENSE.txt") {
        rename { "${it}_${project.base.archivesName.get()}" }
    }
}

// 发布到 Maven 时使用的坐标。
publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            artifactId = project.property("archives_base_name") as String
            from(components["java"])
        }
    }

    // 发布仓库的写法见 https://docs.gradle.org/current/userguide/publishing_maven.html
    repositories {
        // 发布目标写在这里。上面的 repositories 用来拉依赖，这里只用于发布。
    }
}
