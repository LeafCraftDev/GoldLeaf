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

// Standalone GoldLeaf companion replay plugin compiled strictly against :folia-api + :anvil-api
// (zero NMS, zero :folia-server internals, zero PacketEvents; goldleaf-ADR-057 LCTK-07).
dependencies {
    compileOnly(project(":folia-api"))
    implementation("io.github.leafcraftdev:anvil-api:1.0.10")
    compileOnly("org.slf4j:slf4j-api:2.0.17")
    compileOnly("org.jspecify:jspecify:1.0.0")

    testImplementation(project(":folia-api"))
    testImplementation("io.github.leafcraftdev:anvil-api:1.0.10")
    testCompileOnly("org.jspecify:jspecify:1.0.0")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
}

tasks.test {
    useJUnitPlatform()
}

// Self-contained drop-in plugin JAR bundling pure-Java :anvil-api (zero NMS / zero external Gradle plugins).
val pluginJar = tasks.register<Jar>("pluginJar") {
    group = "build"
    description = "Builds a self-contained plugins/-ready JAR bundling :anvil-api."
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF", "module-info.class")
    }
}

tasks.named("assemble") {
    dependsOn(pluginJar)
}
