plugins {
    `java-gradle-plugin`
    id("com.gradle.plugin-publish") version "1.2.1"
    `maven-publish`   // also lets the sample resolve the plugin from mavenLocal in CI
}

// The plugin runs in Gradle's JVM (Java 11+); the agent it resolves stays Java 8 compatible.
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

// Single-source the plugin's own version into a runtime resource so PjacocoPlugin.DEFAULT_AGENT_VERSION
// tracks it automatically — there is no hardcoded version constant to forget on a release bump (P1-1:
// a missed DEFAULT_AGENT_VERSION bump previously broke CI with "agent:1.1.0 not found").
val generateVersionResource = tasks.register("generateVersionResource") {
    val versionValue = project.version.toString()
    val outFile = layout.buildDirectory.file("generated/pjacoco-version/version.properties")
    inputs.property("version", versionValue)
    outputs.file(outFile)
    doLast {
        val out = outFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText("version=$versionValue\n")
    }
}
// Wire the generated file into the processed resources (build/resources/main) with an automatic task
// dependency. Done via processResources.from(task) — NOT a sourceSet resources srcDir — so it lands on the
// runtime classpath without being pulled into sourcesJar (which would need its own task dependency).
tasks.named<ProcessResources>("processResources") {
    from(generateVersionResource) { into("io/pjacoco/gradle") }
}

repositories { mavenCentral() }

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testImplementation(gradleTestKit())
    testImplementation("org.jacoco:org.jacoco.core:0.8.12")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

gradlePlugin {
    website.set("https://github.com/testseam/pjacoco")
    vcsUrl.set("https://github.com/testseam/pjacoco.git")
    plugins {
        create("pjacoco") {
            id = "io.github.beltian.pjacoco"
            implementationClass = "io.pjacoco.gradle.PjacocoPlugin"
            displayName = "pjacoco per-test coverage"
            description = "Resolves the pjacoco agent and wires -javaagent for per-test coverage of parallel black-box suites."
            tags.set(listOf("coverage", "jacoco", "testing", "per-test", "javaagent"))
        }
    }
}

// The functional test (TestKit) needs the freshly built agent (shaded) + testkit-core jars, served to
// the generated consumer build via a flatDir repo — no publishing required. evaluationDependsOn makes
// those projects' tasks resolvable here regardless of configuration order.
evaluationDependsOn(":agent")
evaluationDependsOn(":testkit-core")
val agentShadowJar = project(":agent").tasks.named("shadowJar")
val testkitJar = project(":testkit-core").tasks.named("jar")
evaluationDependsOn(":testkit-junit5")
evaluationDependsOn(":testkit-junit4")
val testkitJunit5Jar = project(":testkit-junit5").tasks.named("jar")
val testkitJunit4Jar = project(":testkit-junit4").tasks.named("jar")

tasks.test {
    useJUnitPlatform()
    dependsOn(agentShadowJar, testkitJar)
    systemProperty("pjacoco.it.agentJar", agentShadowJar.get().outputs.files.singleFile.absolutePath)
    systemProperty("pjacoco.it.testkitJar", testkitJar.get().outputs.files.singleFile.absolutePath)
    systemProperty("pjacoco.it.version", project.version.toString())
    dependsOn(testkitJunit5Jar, testkitJunit4Jar)
    systemProperty("pjacoco.it.testkitJunit5Jar", testkitJunit5Jar.get().outputs.files.singleFile.absolutePath)
    systemProperty("pjacoco.it.testkitJunit4Jar", testkitJunit4Jar.get().outputs.files.singleFile.absolutePath)
}
