import io.papermc.paperweight.checkstyle.JavadocTag

plugins {
    `java-library`
    id("io.papermc.paperweight.paper-checkstyle")
}

group = "dev.leafcraft.goldleaf"

repositories {
    maven("https://repo.bluecolored.de/releases")
}

paperCheckstyle {
    customJavadocTags = setOf(
        JavadocTag("governedBy", "a", "Governed By:"),
        JavadocTag("trace", "a", "Trace:")
    )
}

tasks.named<io.papermc.paperweight.checkstyle.tasks.MergeCheckstyleConfigs>("mergeCheckstyleConfigs") {
    overrideConfigFile.set(layout.projectDirectory.file(".checkstyle/checkstyle.xml"))
}

// Standalone BlueMap 5 addon registering native .lca RegionType backed by PaperChunkDataReadSpi (goldleaf-ADR-044 §8.1).
dependencies {
    compileOnly(project(":folia-api"))
    compileOnly("de.bluecolored:bluemap-api:2.8.4")
    compileOnly("de.bluecolored:bluemap-core:5.31") {
        exclude(group = "de.bluecolored", module = "bluemap-api")
    }
    compileOnly("com.flowpowered:flow-math:1.0.3")
    compileOnly("org.slf4j:slf4j-api:2.0.17")
    compileOnly("org.jspecify:jspecify:1.0.0")

    testImplementation(project(":folia-api"))
    testImplementation("de.bluecolored:bluemap-api:2.8.4")
    testImplementation("de.bluecolored:bluemap-core:5.31") {
        exclude(group = "de.bluecolored", module = "bluemap-api")
    }
    testImplementation("com.flowpowered:flow-math:1.0.3")
    testCompileOnly("org.jspecify:jspecify:1.0.0")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
}

tasks.test {
    useJUnitPlatform()
}
