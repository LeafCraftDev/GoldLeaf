import io.papermc.paperweight.checkstyle.JavadocTag

plugins {
    `java-library`
    id("io.papermc.paperweight.paper-checkstyle")
}

group = "dev.leafcraft.goldleaf"

paperCheckstyle {
    customJavadocTags = setOf(
        JavadocTag("governedBy", "a", "Governed By:"),
        JavadocTag("trace", "a", "Trace:")
    )
}

tasks.named<io.papermc.paperweight.checkstyle.tasks.MergeCheckstyleConfigs>("mergeCheckstyleConfigs") {
    overrideConfigFile.set(layout.projectDirectory.file(".checkstyle/checkstyle.xml"))
}

// Keep :storage-daemon pure-Java with zero Minecraft/NMS dependencies (goldleaf-ADR-043, PITR-05, AUDIT-07).
dependencies {
    implementation("io.github.leafcraftdev:anvil-api:1.0.10")
    implementation("org.slf4j:slf4j-api:2.0.17")
    compileOnly("org.jspecify:jspecify:1.0.0")

    testCompileOnly("org.jspecify:jspecify:1.0.0")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
}

tasks.named<Jar>("jar") {
    manifest {
        attributes(
            "Main-Class" to "dev.leafcraft.goldleaf.storagedaemon.GoldLeafStorageDaemonMain"
        )
    }
}

tasks.test {
    useJUnitPlatform()
}
