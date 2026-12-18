plugins {
    id("net.fabricmc.fabric-loom") version "1.19.7"
}

group = "dev.leafcraft.goldleaf"
version = "0.1.0+mc26.3"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenLocal()
    mavenCentral()
    maven("https://maven.fabricmc.net/")
}

dependencies {
    minecraft("com.mojang:minecraft:26.3")
    implementation("net.fabricmc:fabric-loader:0.19.5")
    implementation("net.fabricmc.fabric-api:fabric-api:0.165.0+26.3")

    // Reuse GoldLeaf's exact .lca v3 codec (zero decoder duplication).
    // Fabric Loom's `include` is non-transitive, so bundle anvil-api's bit-api dependency explicitly.
    implementation("io.github.leafcraftdev:anvil-api:1.0.6")
    include("io.github.leafcraftdev:anvil-api:1.0.6")
    include("io.github.leafcraftdev:bit-api:1.0.0")

    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
