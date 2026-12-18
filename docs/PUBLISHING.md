# Publishing pjacoco artifacts

The build produces these artifacts (single lockstep SemVer; bump with `-PreleaseVersion=x.y.z`):

| Artifact | Name | Built by | Notes |
|---|---|---|---|
| Agent (`-javaagent`) | `dev.testseam.pjacoco:pjacoco-agent` | Gradle (`:agent`) | the **shaded** jar (relocated jacoco-core + byte-buddy) |
| Testkit core | `dev.testseam.pjacoco:pjacoco-testkit` | Gradle | zero-dep, Java 8 |
| Testkit JUnit 5 | `dev.testseam.pjacoco:pjacoco-testkit-junit5` | Gradle | `PjacocoExtension` |
| Testkit JUnit 4 | `dev.testseam.pjacoco:pjacoco-testkit-junit4` | Gradle | `PjacocoRule` |
| Testkit REST Assured | `dev.testseam.pjacoco:pjacoco-testkit-restassured` | Gradle | baggage filter |
| Gradle plugin | `dev.testseam.pjacoco` (plugin id) | Gradle (`:gradle-plugin`) | Gradle Plugin Portal |
| Maven plugin | `dev.testseam.pjacoco:pjacoco-maven-plugin` | Maven (`maven-plugin/`) | `prepare-agent` goal |
| Relocation POMs | `io.github.beltian.pjacoco:<each artifactId above>` | Gradle (`:legacy-relocation`) | POM only, points at `dev.testseam.pjacoco` (since v3.0.0) |

## Local validation (no credentials — this is what CI runs on every PR)

```bash
# 1) Libraries + agent (shaded) + Gradle plugin to your local Maven repo
#    (:gradle-plugin:publishToMavenLocal is required for the gradle-sample consumer to resolve the
#     dev.testseam.pjacoco plugin id from mavenLocal — see ci.yml "gradle-sample" job)
./gradlew :agent:publishToMavenLocal \
  :testkit-core:publishToMavenLocal :testkit-junit5:publishToMavenLocal \
  :testkit-junit4:publishToMavenLocal :testkit-restassured:publishToMavenLocal \
  :gradle-plugin:publishToMavenLocal

# 2) Maven plugin (resolves dev.testseam.pjacoco:pjacoco-agent from step 1)
mvn -f maven-plugin/pom.xml install

# 3) End-to-end consumers
mvn -f samples/maven-sample/pom.xml test     # produces target/pjacoco/T1.exec
./gradlew :gradle-plugin:test                # the TestKit consumer produces build/pjacoco/T1.exec
./gradlew -p samples/gradle-sample test      # the gradle-sample consumer (resolves plugin from mavenLocal)
```

The Gradle modules' POM metadata (MIT license, scm, developers) and GPG signing are already configured
in the root `build.gradle.kts`; signing is **gated** — it activates only when `SIGNING_KEY` is present,
so local builds without keys still work. NOTE: the standalone `maven-plugin/pom.xml` does **not** yet
carry the Central-required POM metadata (url/licenses/developers/scm) or `maven-gpg-plugin` — wiring that
is part of the deferred public-publish work (REQ-D03).

## v3.0.0 coordinates: two Central accounts (2026-12-18)

v3.0.0 moved every coordinate from `io.github.beltian.pjacoco` to `dev.testseam.pjacoco` (Gradle plugin id
`io.github.beltian.pjacoco` → `dev.testseam.pjacoco`). The two namespaces are verified in **different**
Central Portal accounts:

| Namespace | Central account | Verified by | Used for | GitHub secrets |
|---|---|---|---|---|
| `dev.testseam` | testseam account (email sign-up) | DNS TXT on `testseam.dev` (Route 53) | agent, 4 testkits, maven-plugin | `CENTRAL_TESTSEAM_USERNAME`, `CENTRAL_TESTSEAM_PASSWORD` |
| `io.github.beltian` | beltian GitHub sign-in | GitHub account (auto) | relocation POMs only | `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` (unchanged from v2) |

`SIGNING_KEY`/`SIGNING_PASSWORD` (GPG) and `GRADLE_PUBLISH_KEY`/`GRADLE_PUBLISH_SECRET` (Plugin Portal)
are shared by both and unchanged.

What `release.yml` does for a 3.x version:

1. Fails **before tagging** if the beltian token exists but the testseam token does not (v3 secrets never
   set up) — otherwise the run would tag and then skip every Central step.
2. Uploads the libraries bundle (`pjacoco-$VERSION`) and the maven-plugin with the **testseam** token.
3. Builds `:legacy-relocation` (six POM-only artifacts under `io.github.beltian.pjacoco` at `$VERSION`,
   each `<relocation>` → `dev.testseam.pjacoco:<same artifactId>:$VERSION`; `:legacy-relocation:check`
   guards group/artifactId/version), zips `build/legacy-relocation-bundle.zip` and uploads it
   (`pjacoco-relocation-$VERSION`) with the **beltian** token. `:legacy-relocation:check` also runs in
   `ci.yml` and in the pre-tag build step, so a broken relocation fails before anything is tagged.
4. Publishes `dev.testseam.pjacoco` to the Plugin Portal (same API key).

All Central uploads are `USER_MANAGED`. **Publish order in the Portal UI:** testseam account
`pjacoco-$VERSION` (+ maven-plugin) first; check it is live; then beltian account
`pjacoco-relocation-$VERSION`. A relocation published first would point at an artifact that does not exist yet.

If the relocation upload fails after the tag exists, re-run only that step with `publish-retry.yml`
(`relocation_poms: true`, v3+ tags only; uses the beltian token).

Plugin Portal: a new plugin id (and a new Maven group) goes through manual approval again; for a
custom-domain id the Portal admins email a DNS TXT record to add as proof of `testseam.dev` ownership
(<https://plugins.gradle.org/docs/publish-plugin>). The old id `io.github.beltian.pjacoco` cannot be
relocated and stays at 2.1.0.

Local check of the relocation chain (verified 2026-12-18, Maven 3.9 and Gradle 8.10): with the new
artifacts and the relocation POMs in one file repository, a consumer that declares
`io.github.beltian.pjacoco:pjacoco-testkit-junit5:3.0.0` and the maven-plugin under the old groupId
resolves `dev.testseam.pjacoco:*:3.0.0` and runs `prepare-agent`, with a relocation warning.

## Public release (credentials-gated) — WIRED into `release.yml` (2026-07-28, REQ-D03)

> v3.0.0 note: the coordinates and Central secrets changed — see "v3.0.0 coordinates: two Central
> accounts" above. The rest of this block is the v2 history.
>
> Status: as of **v2.0.0** the coordinates are `io.github.beltian.pjacoco:*` (plugin id
> `io.github.beltian.pjacoco`) and `release.yml` carries three **secrets-gated** publish steps that
> run automatically after the GitHub Release once the corresponding secrets exist (absent secrets →
> steps are skipped, the GitHub Release is unaffected):
>
> 1. **Libraries → Central Portal**: agent + 4 testkits publish into `build/staging-deploy`
>    (signed, checksummed), `centralBundle` zips the tree, and the bundle is POSTed to the Portal
>    Publisher API with `publishingType=USER_MANAGED` — artifacts wait for a manual **Publish**
>    click at <https://central.sonatype.com/publishing>.
> 2. **maven-plugin → Central**: `mvn -Pcentral deploy` (gpg + central-publishing-maven-plugin,
>    `autoPublish=false` — same manual-publish policy).
> 3. **Gradle plugin → Plugin Portal**: `:gradle-plugin:publishPlugins` (reads
>    `GRADLE_PUBLISH_KEY`/`GRADLE_PUBLISH_SECRET` from the environment).
>
> **Current status (2026-07-28):** Maven Central is **LIVE** — all six `io.github.beltian.pjacoco`
> v2.0.0 artifacts are on repo1.maven.org and were verified end-to-end from a clean repository
> (fresh `-Dmaven.repo.local`, parallel JUnit 5 consumer, per-test `.exec` produced). The Gradle
> plugin is **pending first-time Plugin Portal approval** (manual review, email notification).
>
> **One-time setup — COMPLETED 2026-07-28** (kept for reference):
> - Sign in to <https://central.sonatype.com> with the **beltian** GitHub account → the
>   `io.github.beltian` namespace auto-verifies → generate a user token → GitHub secrets
>   `MAVEN_CENTRAL_USERNAME`/`MAVEN_CENTRAL_PASSWORD`.
> - Generate a GPG key, publish the public key to a keyserver, register secrets
>   `SIGNING_KEY` (ASCII-armored private key) / `SIGNING_PASSWORD`.
> - Register the Gradle Plugin Portal API keys (`GRADLE_PUBLISH_KEY`/`GRADLE_PUBLISH_SECRET`).
>
> After the first successful publish: flip `USER_MANAGED`→`AUTOMATIC` / `autoPublish=true` if the
> manual click becomes ceremony, and update the README's "not yet published" warning.

## (superseded) original deferred-wiring notes

> Status (2026-06-20): as of **v1.3.0**, `release.yml` attaches the **agent shaded jar + the four
> testkit jars (`pjacoco-testkit[-junit5|-junit4|-restassured]`) + the maven-plugin jar** to the GitHub
> Release (named by their Maven artifactId, e.g. `pjacoco-agent-1.3.0.jar`). What is still **not** wired
> is the **public-repository upload** (Maven Central / Gradle Plugin Portal) below — the deferred,
> credentials-gated follow-up tracked as REQ-D03 in
> `docs/superpowers/requirements/2026-06-20-distribution-onboarding-requirements.md`. Until that lands,
> consume the modules via `publishToMavenLocal` or grab the GitHub Release jars directly (the Gradle
> plugin id still resolves only via the Plugin Portal / mavenLocal).

Once wired, these steps will run from the `release` workflow and only execute when the corresponding
secrets exist.

### Required secrets

| Target | Secrets |
|---|---|
| Maven Central (libraries + maven plugin, `dev.testseam`, v3.0.0+) | `CENTRAL_TESTSEAM_USERNAME`, `CENTRAL_TESTSEAM_PASSWORD` (testseam Central Portal token), `SIGNING_KEY` (ASCII-armored GPG private key), `SIGNING_PASSWORD` |
| Maven Central (relocation POMs, `io.github.beltian`; all of v2.x) | `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` (beltian Central Portal token), same signing secrets |
| Gradle Plugin Portal (gradle plugin) | `GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET` |

### Gradle plugin → Gradle Plugin Portal

```bash
GRADLE_PUBLISH_KEY=… GRADLE_PUBLISH_SECRET=… ./gradlew :gradle-plugin:publishPlugins
```

### Libraries → Maven Central (Sonatype **Central Portal**, not legacy OSSRH)

Signing + POM metadata are in place. The remaining wiring is the Central Portal upload step: apply
`com.vanniktech.maven.publish` (or the Central Portal `central-publishing-maven-plugin` for the maven
plugin), which bundles the signed artifacts and uploads them via the Portal Publisher API at
`https://central.sonatype.com`. The legacy OSSRH/nexus-staging JIRA flow is **not** used.

> Namespace: RESOLVED (2026-07-28) — `io.github.beltian` via the beltian GitHub account
> (auto-verified on Central sign-in); groupId `io.github.beltian.pjacoco` through v2.x.
> v3.0.0+: `dev.testseam` (DNS TXT on `testseam.dev`, separate Central account); groupId `dev.testseam.pjacoco`.
