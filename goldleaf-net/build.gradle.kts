plugins {
    id("net.fabricmc.fabric-loom") version "1.19.7"
}

group = "dev.leafcraft.goldleaf"
version = "0.1.0+mc26.3"

base {
    archivesName.set("goldleaf-net")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenLocal()
    mavenCentral()
    maven("https://maven.fabricmc.net/")
    maven("https://maven.neoforged.net/releases")
}

dependencies {
    minecraft("com.mojang:minecraft:26.3")
    implementation("net.fabricmc:fabric-loader:0.19.5")
    implementation("net.fabricmc.fabric-api:fabric-api:0.165.0+26.3")

    // Compile-only NeoForge APIs so one universal client JAR runs on both Fabric and NeoForge (MC 26.1.2-26.3).
    compileOnly("net.neoforged:neoforge:26.1.2.71:universal") { isTransitive = false }
    compileOnly("net.neoforged.fancymodloader:loader:11.0.13") { isTransitive = false }
    compileOnly("net.neoforged:bus:8.0.5") { isTransitive = false }

    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
}

tasks.named<ProcessResources>("processResources") {
    from(projectDir) {
        include("LICENSE-MIT")
        into("META-INF")
    }
}

tasks.test {
    dependsOn(tasks.named("jar"))
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    doFirst {
        val jarFile = tasks.named<org.gradle.jvm.tasks.Jar>("jar").get().archiveFile.get().asFile
        systemProperty("goldleaf.net.jar.path", jarFile.absolutePath)
    }
}
