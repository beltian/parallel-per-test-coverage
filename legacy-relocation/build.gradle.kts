// Relocation POMs for the pre-v3 coordinates (v3.0.0 moved io.github.beltian.pjacoco -> dev.testseam.pjacoco).
//
// For every published artifactId this module emits a POM-only publication at the OLD groupId and the
// CURRENT version whose <distributionManagement><relocation> points at the new groupId (same artifactId,
// same version). Maven and Gradle both follow it: a consumer that bumps
// io.github.beltian.pjacoco:pjacoco-agent to 3.x resolves dev.testseam.pjacoco:pjacoco-agent:3.x.
//
// The old namespace (io.github.beltian) lives in a DIFFERENT Central account than dev.testseam, so these
// POMs go into their own staging dir + bundle (legacyRelocationBundle) and are uploaded with that
// account's token (release.yml "Publish relocation POMs"). They never enter the main centralStaging
// bundle. Publish order: new coordinates first, relocation second, so a relocation never points at an
// artifact that is not live yet.
plugins {
    base
    `maven-publish`
}

val legacyGroup = "io.github.beltian.pjacoco"
val newGroup = project.group.toString()   // dev.testseam.pjacoco (root allprojects)
val relocatedArtifactIds = listOf(
    "pjacoco-agent",
    "pjacoco-testkit",
    "pjacoco-testkit-junit5",
    "pjacoco-testkit-junit4",
    "pjacoco-testkit-restassured",
    "pjacoco-maven-plugin",
)

publishing {
    repositories {
        maven {
            name = "legacyStaging"
            url = uri(rootProject.layout.buildDirectory.dir("legacy-staging-deploy"))
        }
    }
    publications {
        relocatedArtifactIds.forEach { aid ->
            create<MavenPublication>("relocation-$aid") {
                groupId = legacyGroup
                artifactId = aid
                version = project.version.toString()
                pom {
                    packaging = "pom"
                    name.set("$aid (relocated)")
                    description.set("Relocated to $newGroup:$aid. Update your build to the new groupId.")
                    distributionManagement {
                        relocation {
                            groupId.set(newGroup)
                            artifactId.set(aid)
                            version.set(project.version.toString())
                            message.set("pjacoco moved to $newGroup in v3.0.0 (same artifactId and version). " +
                                    "See https://github.com/testseam/pjacoco#migrating-from-2x")
                        }
                    }
                }
            }
        }
    }
}

// Guard: every relocation POM points at the new group, same artifactId and the current version.
// Reverting any of the three (e.g. a copy-paste that keeps the old group) fails `check`.
val pomTasks = relocatedArtifactIds.map { aid -> "generatePomFileForRelocation-${aid}Publication" }
val verifyRelocationPoms = tasks.register("verifyRelocationPoms") {
    val ver = project.version.toString()
    val pomFiles = pomTasks.map { name -> tasks.named<GenerateMavenPom>(name).map { it.destination } }
    dependsOn(pomTasks)
    inputs.property("coordinates", "$legacyGroup->$newGroup:$ver")
    doLast {
        pomFiles.zip(relocatedArtifactIds).forEach { (file, aid) ->
            val xml = file.get().readText()
            val reloc = Regex("<relocation>(.*?)</relocation>", RegexOption.DOT_MATCHES_ALL)
                    .find(xml)?.groupValues?.get(1)
                    ?: throw GradleException("$aid relocation POM has no <relocation> block")
            require(xml.contains("<groupId>$legacyGroup</groupId>")) { "$aid relocation POM must be published under $legacyGroup" }
            require(xml.contains("<packaging>pom</packaging>")) { "$aid relocation POM must have packaging pom" }
            require(reloc.contains("<groupId>$newGroup</groupId>")) { "$aid must relocate to $newGroup" }
            require(reloc.contains("<artifactId>$aid</artifactId>")) { "$aid must relocate to the same artifactId" }
            require(reloc.contains("<version>$ver</version>")) { "$aid must relocate to version $ver" }
        }
    }
}
tasks.named("check") { dependsOn(verifyRelocationPoms) }
