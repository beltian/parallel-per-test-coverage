# pjacoco

> 🇰🇷 [한국어](README.md) · 🇬🇧 **English** (this page)

<p align="center">
  <a href="https://github.com/testseam/pjacoco/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/testseam/pjacoco/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://github.com/testseam/pjacoco/actions/workflows/jacoco-canary.yml"><img alt="JaCoCo version canary" src="https://github.com/testseam/pjacoco/actions/workflows/jacoco-canary.yml/badge.svg"></a>
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-yellow.svg"></a>
  <img alt="Java" src="https://img.shields.io/badge/Java-8%2B-orange">
  <img alt="JaCoCo" src="https://img.shields.io/badge/JaCoCo-0.8.11%E2%80%930.8.13-brightgreen">
  <a href="https://central.sonatype.com/artifact/dev.testseam.pjacoco/pjacoco-agent"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/dev.testseam.pjacoco/pjacoco-agent"></a>
  <a href="README.md"><img alt="Docs" src="https://img.shields.io/badge/Docs-KO%20%7C%20EN-green"></a>
</p>

A Java agent that **separates the code coverage each test produces — with zero cross-contamination —
even when tests run in parallel and interleave requests against the same server**. The output is
**vanilla-JaCoCo-compatible `.exec`**, one file per `testId`, so the existing JaCoCo / Sonar /
`jacococli` ecosystem works unchanged.

## Why

JaCoCo was **not designed for per-test separation.** Runtime data accumulates in a single global
`ExecutionDataStore` (keyed by classId); `sessionId` is just a *label* stamped at dump time — there
is no per-session partitioning. Splitting parallel tests by `sessionId` is therefore not a misuse but
**structurally impossible**. The probe (`$jacocoData` boolean[]) is an intentional "unsynchronized
write, minimal overhead" design with no room for a test/request context dimension.

This project solves it **from the outside, without forking JaCoCo** — borrowing and validating the
pattern Datadog's `dd-trace-java` proved: hook the probe-insertion site at instrumentation time and
emit an **additive** call that mirrors each probe into a per-test store. (Deep dive:
[`docs/research/m4-mechanism/`](docs/research/m4-mechanism/).)

## How it works

A **single, self-contained agent** attaches to the target app JVM via `-javaagent`. The `testId`
arrives on each inbound request as an **OpenTelemetry Baggage** header (`baggage: test.id=...`), and an
explicit **control endpoint** defines the flush boundary.

```
Test harness                          Target app JVM  (-javaagent:pjacoco-agent.jar)
   │                                   ┌──────────────────────────────────────────────┐
   │ setup:                            │ premain: embed jacoco-core + ByteBuddy advice  │
   │   POST /__coverage__/test/start ──┼─► TestStoreRegistry: create the T1 store        │
   │       ?testId=T1                  │                                                │
   │ requests (parallel):              │  ServletAdvice: baggage → CoverageContext=T1   │
   │   GET /api/...                    │       (per-request ThreadLocal store)          │
   │   baggage: test.id=T1          ───┼─►  instrumented probes fire                     │
   │                                   │     → CoverageBridge.recordCoverage(...)        │
   │                                   │     → recorded into T1 (global array untouched) │
   │ teardown:                         │                                                │
   │   POST /__coverage__/test/stop ───┼─► flush → coverage/T1.exec  +  T1.json          │
   │       ?testId=T1                  └──────────────────────────────────────────────┘
```

- **Instrumentation**: jacoco-core's `Instrumenter` directly — identical `classId` (CRC64) + probe
  scheme to vanilla.
- **Routing**: right after jacoco's own probe, an additive `CoverageBridge.recordCoverage(Class,
  classId, probeId)` mirrors the hit into the active thread's `testId` store. JaCoCo's global array is
  left intact — if our logic dies, normal behavior survives (additive).
- **Isolation**: the context is a ThreadLocal `TestStore` reference → zero cross-contamination across
  parallel workers.
- **Output**: one `.exec` per testId + a `.json` sidecar + a startup `manifest.json` header.

> **Keystone check**: in a single instrument+run, the per-test probe array equals jacoco's global array
> **byte-for-byte** (`GoldenEquivalenceIT`); concurrent isolation is proven too (`spike/`, e2e).

## Quick start (recommended)

<a id="migrating-from-2x"></a>
### Migrating from 2.x (v3.0.0 coordinate change)

> ⚠️ **v3.0.0 BREAKING — coordinates (groupId) changed:** `io.github.beltian.pjacoco:*` → **`dev.testseam.pjacoco:*`**,
> Gradle plugin id `io.github.beltian.pjacoco` → **`dev.testseam.pjacoco`**. The repository moved to the
> [testseam](https://github.com/testseam) organization and the coordinates follow the testseam umbrella name.
> artifactIds, Java package names (`io.pjacoco.*`), and agent options/system properties (`pjacoco.*`) are
> **unchanged** — only the groupId and the plugin id in your build need updating.
>
> | What | 2.x | 3.x |
> |---|---|---|
> | Maven groupId (agent, four testkits, maven-plugin) | `io.github.beltian.pjacoco` | `dev.testseam.pjacoco` |
> | Gradle plugin id | `io.github.beltian.pjacoco` | `dev.testseam.pjacoco` |
> | Maven `pluginGroups` (if you use the `pjacoco:` prefix) | `io.github.beltian.pjacoco` | `dev.testseam.pjacoco` |
>
> - **Maven dependencies and the Maven plugin:** bumping the old coordinates to a 3.x version still works —
>   a relocation POM forwards to the new coordinates (Maven and Gradle both follow it, with a relocation
>   warning in the build log). Change the groupId to silence the warning.
> - **Gradle plugin id:** the Plugin Portal cannot relocate plugin ids, so the old id stops at **2.1.0**.
>   Switch to `plugins { id("dev.testseam.pjacoco") version "3.0.0" }` to get 3.x.
> - If one build pulls in both old-coordinate 2.x and new-coordinate 3.x, the differing groupIds are not
>   seen as a conflict and the classes load twice. Move everything to the new coordinates.
>
> History: v2.0.0 changed `io.pjacoco:*` → `io.github.beltian.pjacoco:*` (plugin id `io.pjacoco.gradle` →
> `io.github.beltian.pjacoco`). ≤1.4.1 stays on `io.pjacoco`, 2.x on `io.github.beltian.pjacoco`.

> ✅ **Published on Maven Central (v3.0.0+; 2.x under the old coordinates):** the `dev.testseam.pjacoco:*` coordinates (agent,
> the four testkits, and the maven-plugin) resolve straight from Maven Central — **Maven users can
> copy the examples below verbatim.** No extra repository configuration needed.
>
> ✅ **Published on the Gradle Plugin Portal:** `plugins { id("dev.testseam.pjacoco") version "3.0.0" }`
> resolves straight from the Portal — copy the examples below verbatim, no extra setup.
> (A new plugin id resolves only once the Portal's manual approval completes; until then use the old id
> `io.github.beltian.pjacoco` at 2.1.0.)
>
> (To install everything from source in one step: `./scripts/install-local.sh`.)
>
> **If building from source is inconvenient**, v1.3.0+ [GitHub Releases](../../releases/latest) attach the
> **agent, the four testkit jars, and the maven-plugin jar** as assets — download them and `mvn
> install:install-file` (or use a Gradle `flatDir`); the Gradle plugin id still resolves via the Plugin
> Portal / mavenLocal — it is **not** among the release assets.
>
> ```bash
> # v1.4.1+ jars embed their POMs, so they install without GAV flags. Order: agent first (the plugin and testkits reference it).
> mvn install:install-file -Dfile=pjacoco-agent-3.0.0.jar \
>   -DgroupId=dev.testseam.pjacoco -DartifactId=pjacoco-agent -Dversion=3.0.0 -Dpackaging=jar   # agent is a shaded jar, so pass the GAV
> mvn install:install-file -Dfile=pjacoco-testkit-3.0.0.jar            # embedded POM
> mvn install:install-file -Dfile=pjacoco-testkit-junit5-3.0.0.jar     # embedded POM (pulls testkit-core transitively)
> mvn install:install-file -Dfile=pjacoco-maven-plugin-3.0.0.jar       # embedded POM
> ```
> ≤1.4.0 release jars carry no testkit POMs, so they install with stub POMs — in that case add
> `pjacoco-testkit` (core) to your dependencies **manually**.
>
> Publishing procedure and validation: [`docs/PUBLISHING.md`](docs/PUBLISHING.md).

Add the build **plugin + testkit**. The plugin resolves the agent and connects it via `-javaagent`; the
testkit owns the per-test boundary (start/stop) and `baggage: test.id=...` propagation. Copy-and-run
examples: [`samples/gradle-sample`](samples/gradle-sample) · [`samples/maven-sample`](samples/maven-sample)
([how to run](samples/README.md)).

**Gradle** (`build.gradle.kts`):

```kotlin
plugins { id("dev.testseam.pjacoco") version "3.0.0" }

pjacoco {
    includes.set(listOf("com.example.*"))
    attachTo.set(listOf("integrationTest"))   // inject the agent + control-url into this test JVM
}
dependencies {
    testImplementation("dev.testseam.pjacoco:pjacoco-testkit-junit5:3.0.0")
    testImplementation("dev.testseam.pjacoco:pjacoco-testkit-restassured:3.0.0")
}
```

```java
@ExtendWith(io.pjacoco.testkit.junit5.PjacocoExtension.class)   // per-test start/stop + test.id
class OwnerBlackBoxIT {
    @BeforeAll static void enable() { io.pjacoco.testkit.restassured.PjacocoRestAssured.enable(); } // baggage
    // ... parallel REST Assured black-box tests ...
}
```

> For a separately-launched server, point `attachTo` at the test task (testkit side gets the
> control-url) and wire the exposed `pjacoco.agentJvmArg` property onto the server launch. For JUnit 4
> use `@Rule PjacocoRule` from `dev.testseam.pjacoco:pjacoco-testkit-junit4`.

**Maven** (`pom.xml`): `prepare-agent` sets `pjacoco.argLine`, which surefire references.

```xml
<plugin>
  <groupId>dev.testseam.pjacoco</groupId><artifactId>pjacoco-maven-plugin</artifactId><version>3.0.0</version>
  <executions><execution><goals><goal>prepare-agent</goal></goals></execution></executions>
  <configuration><includes><include>com.example.*</include></includes></configuration>
</plugin>
<plugin>
  <groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId>
  <configuration><argLine>${pjacoco.argLine}</argLine></configuration>
</plugin>
```

> Artifact names: agent `dev.testseam.pjacoco:pjacoco-agent`, testkit `dev.testseam.pjacoco:pjacoco-testkit[-junit5|-junit4|-restassured]`,
> Gradle plugin id `dev.testseam.pjacoco`, Maven plugin `dev.testseam.pjacoco:pjacoco-maven-plugin`. Everything
> resolves straight from Maven Central and the Gradle Plugin Portal (no local install needed) —
> publishing procedure and validation: [`docs/PUBLISHING.md`](docs/PUBLISHING.md).

## In-process per-test coverage (no servlet boundary)

Synchronous in-JVM tests — pure unit tests, MockMvc, in-process integration tests — also produce one
`.exec` per testId. The SUT runs **on the test thread**, so no HTTP request or servlet boundary is
needed; each test method's start and end are the flush boundary.

**Prerequisites (this path):** JUnit 5 (Jupiter) or JUnit 4 on the test classpath; JDK 8+ to run;
JDK 17+ to build from source.

**Recommended: plugin + testkit.** Add the `dev.testseam.pjacoco` plugin and the `pjacoco-testkit-junit5`
dependency, and the JUnit 5 extension applies across the whole suite automatically (no annotation).
The Gradle plugin enables JUnit 5 extension autodetection for you, so no `@ExtendWith` is needed — on
Maven you enable it via `junit-platform.properties` (covered under "JUnit 5 auto-registration on Maven"
below). JUnit 4 is handled by the agent, so it needs no `@Rule` either.

```kotlin
plugins { id("dev.testseam.pjacoco") version "3.0.0" }

pjacoco {
    attachTo.set(listOf("test"))          // the test task(s) to inject the agent into
    includes.set(listOf("com.example.*")) // the in-process path needs no control-url
}
dependencies {
    testImplementation("dev.testseam.pjacoco:pjacoco-testkit-junit5:3.0.0")   // JUnit 5 applied automatically
    // JUnit 4 works from the agent alone — no dependency, no @Rule
}
```

**Run it / find the results.** Run the test task the agent is attached to (e.g. `./gradlew test`). The
per-test files land in the output directory (Gradle default `build/pjacoco/`, Maven plugin default `target/pjacoco/`), one
`<FQN>#<method>.exec` (plus a matching `.json` sidecar) per test, alongside a single whole-run
`aggregate.exec`.

**To register the testkit yourself** (e.g. with auto-apply turned off), name the extension/rule:

```java
@ExtendWith(io.pjacoco.testkit.junit5.PjacocoInProcessExtension.class)   // JUnit 5
class CalcTest { /* in-JVM test that calls the SUT directly */ }
```

```java
class CalcTest {   // JUnit 4
    @Rule public final io.pjacoco.testkit.junit4.PjacocoInProcessRule pjacoco =
            new io.pjacoco.testkit.junit4.PjacocoInProcessRule();
}
```

> To turn auto-apply off: JUnit 5 extension auto-registration is `pjacoco { autoDetectExtensions.set(false) }`,
> the JUnit 4 agent handling is `pjacoco { junit4Auto.set(false) }`. (On Maven there is no plugin flag for
> JUnit 5 auto-registration — control it via `junit-platform.properties`
> (`junit.jupiter.extensions.autodetection.enabled=true`) or surefire `systemPropertyVariables`; only the
> JUnit 4 handling is turned off with `<junit4Auto>false</junit4Auto>`.)

### JUnit 5 auto-registration on Maven

The Maven plugin sets only `pjacoco.argLine` and does not touch the JUnit platform config, so enable
auto-apply yourself with either:

- one line in `src/test/resources/junit-platform.properties`:
  `junit.jupiter.extensions.autodetection.enabled=true`
- or the same value passed as a system property in the surefire config:
  `<systemPropertyVariables><junit.jupiter.extensions.autodetection.enabled>true</junit.jupiter.extensions.autodetection.enabled></systemPropertyVariables>`

## Whole-run aggregate file

Alongside the per-test `.exec` files, a single **`aggregate.exec` covering the whole run** is written
by default at JVM shutdown into the same output directory. Its format is vanilla JaCoCo, so `jacococli`
and Sonar read it as-is.

- Rename it: Gradle `pjacoco { aggregateFile.set("all.exec") }` / Maven `<aggregateFile>all.exec</aggregateFile>`
  (agent option `aggregateFile=`). The default name is `aggregate.exec`.
- Disable it: Gradle `pjacoco { aggregate.set(false) }` / Maven `<aggregate>false</aggregate>` (agent option `aggregate=false`).
- One aggregate file is produced per target JVM. If you sharded the run, merge them with standard tooling:
  `java -jar jacococli.jar merge shard1/aggregate.exec shard2/aggregate.exec --destfile all.exec`.
- The aggregate is written from the normal shutdown hook. A hard kill (`kill -9`, etc.) skips it.

## Header conventions (Micrometer/Brave B3 support)

When a tracer (OpenTelemetry or Brave/Spring Cloud Sleuth) is attached to the SUT and the agent option
`traceKeyAutoCreate=true` is set, pjacoco keys per-test coverage off the tracer's current traceId instead
of a baggage header, so that coverage from `@Async` methods and other tracer-propagated threads attributes
back to the request that started them. Outside of that tracer-keyed path — i.e. on the ordinary baggage
**fallback** — the agent recognizes three inbound header conventions, checked in order (first valid value
wins):

| Convention | Inbound header | Value format | Typical stack |
|---|---|---|---|
| W3C Baggage | `baggage` | `test.id=<id>[,...]` | OTel javaagent, testkit default |
| Brave/Micrometer field | `test.id` | `<id>` | Boot 3 + `micrometer-tracing-bridge-brave`'s `remote-fields` |
| legacy Sleuth | `baggage-test.id` | `<id>` | Boot 2 / Sleuth-era stacks |

**Emitting field headers from the testkit.** Pass a `HeaderStyle` (`W3C_BAGGAGE` / `FIELD` / `BOTH`) to
`enable()` / `baggageFilter()` to choose the outbound wire format. The existing no-arg `enable()` still
emits `W3C_BAGGAGE` only (no behavior change):

```java
@BeforeAll
static void enable() {
    io.pjacoco.testkit.restassured.PjacocoRestAssured.enable(io.pjacoco.testkit.HeaderStyle.FIELD);
}
```

For the SUT to carry that field header through its own app-level propagation (B3), register it as a
remote field (`application.yml`):

```yaml
management:
  tracing:
    baggage:
      remote-fields: test.id
```

**Priority / conflict rule.** When the tracer-keyed path above is active, none of these headers become
the store key — the key is always the traceId; the header fallback only applies when no tracer context is
active. Within the fallback, `baggage` (W3C) > `test.id` > `baggage-test.id` — the first header with a
valid value wins.

**Precondition for async attribution.** For work handed off to `@Async` methods or an executor to be
attributed to the same tracer-keyed store, the executor needs a context-propagating `TaskDecorator`
(documented for Boot 3 / Spring 6.1):

```java
executor.setTaskDecorator(new org.springframework.core.task.support.ContextPropagatingTaskDecorator());
```

Without it, trace context does not propagate to the async thread, so that work's coverage is not
attributed to the same store.

## Using the agent directly (low level)

You can also drive the agent jar with `-javaagent` yourself, without the plugin.

> **Attaching without the testkit = a vanilla-JaCoCo drop-in (aggregate only).** The default `mode=strict`
> means that without the testkit's per-test start/stop boundary there are zero per-test `.exec` files and
> only the whole-run aggregate (`aggregate.exec`) accumulates — this is the simplest way to get the same
> total coverage as vanilla, with no build changes. Add the plugin + testkit from [Quick
> start](#quick-start-recommended) when you want per-test. Since no control plane is needed, `control=false`
> (or `port=0`) avoids port conflicts.

First get the jar — from [Releases](../../releases/latest), or build it:

```bash
# Download a specific version (find the version on the Releases page)
wget https://github.com/testseam/pjacoco/releases/download/v3.0.0/pjacoco-agent-3.0.0.jar
# Or grab the latest release with the gh CLI
gh release download --repo testseam/pjacoco --pattern 'pjacoco-agent-*.jar'
# Or build it (JDK 17+ to run Gradle; the artifact targets Java 8)
JAVA_HOME=<jdk17+> ./gradlew :agent:shadowJar    # → agent/build/libs/pjacoco-agent.jar
```

> ⚠️ **v1.3.0 BREAKING — agent jar renamed:** `jacocoagent-parallel*.jar` → **`pjacoco-agent*.jar`** (= the
> Maven artifactId `dev.testseam.pjacoco:pjacoco-agent`). **Depend on the coordinate `dev.testseam.pjacoco:pjacoco-agent`, not the
> filename** — scripts that `find`/download by the old name will break. v1.3.0–v1.4.x releases also attach the
> old name `jacocoagent-parallel-<ver>.jar` as a **deprecated alias asset** during the migration window (removed
> afterwards).

Attach it to the target app, then drive the control endpoint from the test harness:

```bash
# 1) Attach to the target app
java -javaagent:pjacoco-agent.jar=destfile=coverage,port=6310,includes=com.example.* \
     -jar your-app.jar

# 2) Open / propagate / close the boundary
curl -XPOST 'http://127.0.0.1:6310/__coverage__/test/start?testId=T1&shardId=s1'
curl -H 'baggage: test.id=T1' 'http://app/api/...'          # propagate testId per request (OTel Baggage)
curl -XPOST 'http://127.0.0.1:6310/__coverage__/test/stop?testId=T1&result=passed'

# (v1.4.0+) binary stop: receive the exec bytes directly in the HTTP response body (no disk file needed)
curl -XPOST -o T1.exec \
  'http://127.0.0.1:6310/__coverage__/test/stop?testId=T1&format=binary&persist=false'
# Response: 200 + exec bytes (204 for an empty store), with X-Pjacoco-TestId/ClassCount/RecordedProbes/
# DroppedProbes/Persisted meta headers. persist defaults to true (the <testId>.exec is still written to
# disk even when received in the response) — disable via the agent option persistOnStop=false or the
# query persist=false.

# 3) Report with standard jacoco tooling
java -jar jacococli.jar report coverage/T1.exec --classfiles app/classes --html out/T1
```

**Control-endpoint contract (tightened in v1.4.1):** every endpoint is **POST-only** (anything else is
405). `stop` for an unknown testId is a **404** on both the text and binary paths (the ≤1.4.0 text path
returned a false `200 "stopped"` — fixed so harnesses detect the failure). An unsupported `format` value
is a **400** and does not consume the in-flight store. The endpoint is **unauthenticated**, so keep the
default loopback binding — binding a non-loopback interface via `address=` logs a warning, and anyone who
can reach it can start/stop/flush collection (be especially careful on shared CI runners).

### Agent options

| option | meaning | default |
|---|---|---|
| `destdir` / `destfile` | output **directory** (many per-test files). Since the value is a directory, not a single file, `destdir` is the clearer alias (`destdir` wins if both are set; avoids confusion with vanilla jacoco's single-file `destfile`). | `coverage` |
| `includes`/`excludes` | instrumentation scope (jacoco `WildcardMatcher`). The default `*` instruments **application classes only** and auto-skips JDK runtime classes (bootstrap/platform loaders: `java.*`/`sun.*`/`jdk.*`/`com.sun.*`, …) — instrumenting those crashes premain with a native JPLIS assertion (same as jacoco `inclbootstrapclasses=false`). | `*` / `` |
| `inclbootstrapclasses` | also instrument JDK runtime classes (bootstrap/platform loaders) — opt-in. Default `false`; enable only if you specifically need JDK-class coverage and accept the risk. | `false` |
| `control` | whether to start the control endpoint (per-test start/stop · trace/map HTTP). **Pure aggregate/in-process users can set `control=false`** to drop the port-bind cost and conflicts entirely (when no testkit/per-test control is needed). | `true` |
| `port`/`address` | control endpoint binding. **`port=0` binds an ephemeral port** (avoids parallel conflicts); the actual port is exposed via the `pjacoco.control-port` system property. | `6310` / `127.0.0.1` (loopback) |
| `autoRegister` | record a testId that arrives without a prior `start` (default strict: not recorded) | `false` |
| `aggregate` | write the whole-run aggregate `.exec` at shutdown | `true` |
| `aggregateFile` | aggregate file name or absolute path. A **`%p` (JVM PID) placeholder** in the name (`aggregate-%p.exec`) namespaces the dump per JVM, so a multi-module reactor where each module forks its own test JVM into the same directory won't overwrite each other (merge afterwards with `jacococli merge`). | `aggregate.exec` |
| `junit4Auto` | let the agent handle JUnit 4 in-process tests automatically | `true` |
| `excludeGenerated` | exclude Spring CGLIB (`$$SpringCGLIB$$`, `$$EnhancerBySpringCGLIB$$`, `$$FastClassBySpringCGLIB$$`, `$$EnhancerByCGLIB$$`) and Hibernate (`$HibernateProxy$`) generated proxies from instrumentation. **Merged** with your `excludes` (`excludes=a*` → `a*:<generated patterns>`); the original classes are still instrumented. Removes class ids no report can match. `false` restores the old behaviour. | `true` |
| `unattributedExec` | keep probes that reached no test in diagnostic execs instead of only counting them: `_startup` (before any test store existed), `_unattributed` (between tests, 0 active), `_ambiguous` (2+ active), `_single-active` (1 active but no thread context — still counted in that test's `droppedProbes`). Written at shutdown as `_diagnostics/<name>-<pid>-<nonce>.exec`, so they never overwrite a test exec of the same name and several JVMs can share one directory (the random per-JVM nonce keeps containers that all run as pid 1 apart). Together with the per-test execs they add up to the whole-run aggregate. | `false` |
| `testKeyHeader` | use this header's value as the testId (wins over the trace id). Read from HTTP request headers and from message consumers — JMS `MessageListener` (javax/jakarta), Spring JMS `SessionAwareMessageListener`, Spring Kafka record listeners, Spring AMQP `MessageListener`/`ChannelAwareMessageListener` (Kafka header / JMS property / AMQP header). The context is pinned for the listener call (a tracer scope can't replace it) and restored afterwards. Keys follow the normal registry contract (strict: only `start`ed testIds; `autoRegister=true` creates them). When the header is present but refused (unregistered, or containing `/`, `\`, `..`, control characters, or longer than 200 UTF-8 bytes) the request/message does not fall through to the trace id: it is credited to no test. Path-like keys are refused even with `autoRegister` and counted in the `unsafeTestKeys` metric. Kafka batch listeners are not covered yet. | — (off) |
| `commitSha` | written to the manifest header (or env `PJACOCO_COMMIT`) | — |

## Output

```
coverage/
  T1.exec        # vanilla JaCoCo format (jacococli/Sonar/TIA as-is)
  T1.json        # sidecar: testId, result, classCount, retryCount, shardId, status, durationMs, incompleteAttribution/droppedProbes/attribution (on loss),
                 #   flushCount, generation, keySource (control/header/otel/brave/baggage…), firstProbeAtMillis, lastProbeAtMillis, …
                 #   when the same testId flushes again (generation>0) the exec is OR-merged with the file on disk and the sidecar's classCount/recordedProbes describe the merged exec
  _diagnostics/_startup-<pid>-<nonce>.exec … # only with unattributedExec=true: diagnostic execs for probes no test received
  manifest.json  # global header: schemaVersion, jacocoVersion, commitSha, precision (once, at premain)
```

## Example: per-test coverage of a parallel black-box suite — spring-petclinic (Spring Boot 4 / jakarta)

A full walkthrough of attaching this agent to
[spring-petclinic](https://github.com/baekchangjoon/spring-petclinic)'s `@Tag("blackbox")` out-of-process
REST Assured suite (run in parallel) to get **one `.exec` per test case**. Assumes both repos are cloned
as siblings under one parent directory.

```bash
# Run from the directory that contains both clones (siblings).

# 1) Build the coverage agent (JDK 17+ to run Gradle; the jar itself targets Java 8).
( cd pjacoco && JAVA_HOME=<jdk17+> ./gradlew :agent:shadowJar )
#   → pjacoco/agent/build/libs/pjacoco-agent.jar

# 2) Build spring-petclinic from source, then start it with the agent attached.
#    includes = the app's packages; the Spring Boot 4 jakarta.servlet / Tomcat 11 stack is supported.
( cd spring-petclinic && ./gradlew bootJar )
java -javaagent:"$PWD/pjacoco/agent/build/libs/pjacoco-agent.jar=destfile=/tmp/petclinic-coverage,port=6310,includes=org.springframework.samples.petclinic.*" \
     -jar "$PWD/spring-petclinic/build/libs/spring-petclinic-4.0.0-SNAPSHOT.jar"

# 3) In another shell, run the parallel black-box suite with per-test coverage routing on.
#    It activates only because -Dpjacoco.control-url is set (otherwise the suite runs unchanged).
( cd spring-petclinic && ./gradlew blackboxTest \
    -Dpetclinic.base-url=http://localhost:8080 \
    -Dpjacoco.control-url=http://127.0.0.1:6310 )
#   → /tmp/petclinic-coverage/<Class#method>.exec   (one vanilla-JaCoCo .exec per test case)

# 4) Report any single test's coverage with standard jacoco tooling.
#    jacococli = org.jacoco:org.jacoco.cli:0.8.12:nodeps (download from Maven Central).
java -jar jacococli.jar report "/tmp/petclinic-coverage/OwnerApiBlackBoxIT#getOwnerById.exec" \
    --classfiles spring-petclinic/build/classes/java/main \
    --sourcefiles spring-petclinic/src/main/java \
    --html /tmp/cov-OwnerGetById
```

> The app-side `test.id` propagation is done by petclinic's JUnit 5 extension `PerTestCoverageExtension`:
> it calls the control endpoint around each test and stamps every request with a
> `baggage: test.id=<Class#method>` header. Threads spawned by `ConcurrencyBlackBoxIT` inherit the same
> `test.id` via an `InheritableThreadLocal`.

## Testing & verification

CI (`ci.yml`) runs the following on PRs and pushes to main.

| layer | what |
|---|---|
| **unit** (`test`) | per-component in-process tests |
| **in-process integration** (`integrationTest`) | `GoldenEquivalenceIT` (vanilla byte-equivalence), `ProbeRoutingIT` |
| **e2e** (`e2eTest`) | real `-javaagent` + embedded Jetty + HTTP black-box spec acceptance (isolation, sidecar, manifest, strict mode, untagged, retry, concurrency) |
| **mutation** (`scripts/mutation-e2e.sh`) | inject 9 mutants into the agent SUT → measure e2e KILLED/SURVIVED |
| **version canary** (`jacoco-canary.yml`) | hook compatibility across jacoco **0.8.11/0.8.12/0.8.13** |
| **coverage** | `jacocoTestReport` measures agent self-coverage + CI summary/artifact |

CI runs the agent suite on a **JDK 11/17/21 matrix** (with `-PcondyRelease` to exercise the Condy
path), plus separate jobs for JDK 8 testkit compatibility, `samples/gradle-sample` (parallel REST
Assured + JUnit 4), and `samples/maven-sample`. The testkit/plugin modules each have their own
unit/functional tests.

```bash
# Agent full suite (multi-module: tasks are prefixed with :agent:)
JAVA_HOME=<jdk17+> ./gradlew :agent:test :agent:integrationTest :agent:e2eTest \
                              :agent:e2eJakartaTest :agent:e2eCondyTest :agent:jacocoTestReport
JAVA_HOME=<jdk17+> ./gradlew test            # every module's unit/functional tests (testkit + plugins)
JAVA_HOME=<jdk17+> ./gradlew -p samples/gradle-sample test   # plugin+testkit end-to-end sample
JAVA_HOME=<jdk17+> scripts/mutation-e2e.sh   # mutation campaign
```

## Layout (Gradle multi-module)

```
agent/                  dev.testseam.pjacoco:pjacoco-agent                   # -javaagent (Bootstrap, ProbeInstrumentation,
                                                                             #   CoverageBridge, ControlEndpoint, inbound SPI …)
testkit-core/           dev.testseam.pjacoco:pjacoco-testkit                 # testkit core (control API, zero deps, Java 8)
testkit-junit5/         dev.testseam.pjacoco:pjacoco-testkit-junit5          # PjacocoExtension
testkit-junit4/         dev.testseam.pjacoco:pjacoco-testkit-junit4          # PjacocoRule
testkit-restassured/    dev.testseam.pjacoco:pjacoco-testkit-restassured     # baggage filter
gradle-plugin/          id "dev.testseam.pjacoco"                            # resolve the agent + wire -javaagent
maven-plugin/           dev.testseam.pjacoco:pjacoco-maven-plugin            # prepare-agent (Maven builds)
legacy-relocation/      io.github.beltian.pjacoco:* (POM only)               # relocation POMs: old io.github.beltian.pjacoco → new coordinates
samples/                gradle-sample · maven-sample         # complete runnable end-to-end examples
spike/                  # M4 instrumentation-mechanism validation PoC (standalone build)
scripts/mutation-e2e.sh # mutation-campaign harness
docs/                   # design specs · publishing guide · research reports
.github/workflows/      # ci.yml (matrix) · release.yml (one-click release) · jacoco-canary.yml
```

## Scope

**In v1**: synchronous servlet stack and synchronous in-JVM tests (pure unit, MockMvc, in-process
integration), line-level vanilla-equivalent `.exec` per testId, Baggage routing, control endpoint,
whole-run aggregate file, failure isolation / memory cap / observability, jacoco option mirroring.

**In-process path limitations**:
- Coverage from work offloaded to async or thread-pool threads is not attributed to that test.
- **When an app background thread (scheduler, pool, …) executes instrumented code**, there is no
  context and the probes are dropped. In that case (1) with **two or more** concurrently active tests,
  the drop is not attributed to any test and is only counted in the global `ambiguousDrops` metric
  (prevents parallel mis-attribution); (2) with exactly one, it is attributed to that test's
  `droppedProbes` **count only** — the coverage does not enter its `.exec` — and since this is a
  "sole active test" heuristic, **drops from unrelated background threads (including threads leaked by
  other tests) can be counted against it**. Suppress small-noise mis-attribution in the single-active
  case with `incompleteAttributionThreshold`. **Recommended:** narrowing `includes` to your production
  packages (e.g. `com.foo.*`) reduces the background-thread drops themselves; if background-thread
  coverage must be attributed to the test, use a tracer + `traceKeyAutoCreate=true`.
- `@Test(timeout)` / `@Rule Timeout` run on a separate thread (JUnit `FailOnTimeout`). **Behavior change
  (v1.2.0+):** for loss visibility, that run is no longer discarded as an empty store but **flushed as an
  `.exec` flagged `incompleteAttribution`** (+ sidecar) — previously there was no `.exec` at all. Scripts/tests
  that assumed "timeout ⇒ no `.exec`" should be revisited (attribution is still partial; identify it via the
  sidecar's `incompleteAttribution`).
- JUnit 5 parameterized/repeated tests get a **unique testId per invocation** (`FQCN#method[1]`, `[2]`,
  …), each with its own `.exec` (v1.4.1+). Previously (≤1.4.0) they shared one testId: sequential runs
  kept only the last invocation, and **parallel runs could silently lose the `.exec` entirely** because
  concurrent invocations overwrote each other's in-flight store (BUG-2). To combine invocations, use
  `jacococli merge` at report time.
- Mixing the in-process and servlet paths in one test task: split them into separate tasks, or turn one
  off with the `autoDetectExtensions` / `junit4Auto` opt-out.
- If a JUnit 4 test under the agent-side zero-touch path makes a synchronous in-process servlet call on
  the test thread, the servlet activation clears the per-test context on exit and the remainder of that
  test is not attributed — set `junit4Auto=false` for such suites, or keep the servlet (black-box) path
  in a separate task.

**Phase 2 (non-goals)**: async/thread-pool context propagation, reactive (WebFlux) / gRPC, drain mode,
time-based TTL eviction, JMX, backend upload.

> The end goal is a drop-in replacement for the serial JaCoCo collection layer of a Test Impact
> Analysis pipeline.

## Design docs

- Distribution & ergonomics (testkit + plugins): [`docs/superpowers/specs/2026-06-16-pjacoco-ergonomics-design.md`](docs/superpowers/specs/2026-06-16-pjacoco-ergonomics-design.md)
- Agent design spec (v1): [`docs/superpowers/specs/2026-06-13-parallel-jacoco-design.md`](docs/superpowers/specs/2026-06-13-parallel-jacoco-design.md)
- Publishing guide (release + secrets): [`docs/PUBLISHING.md`](docs/PUBLISHING.md)
- Third-party licenses: [`THIRD-PARTY-LICENSES.md`](THIRD-PARTY-LICENSES.md)

## References

- [Datadog `dd-trace-java`](https://github.com/DataDog/dd-trace-java) (Apache 2.0) — origin of the hooking pattern we borrowed and validated
- [JaCoCo](https://www.jacoco.org/jacoco/) — the embedded coverage engine

## License

The project's own code is [MIT](LICENSE) © 2026 baekchangjoon.

> **Distributed agent jar notice**: the `-javaagent` jar (`dev.testseam.pjacoco:pjacoco-agent`) **embeds**
> **JaCoCo core (EPL-2.0)** and **Byte Buddy (Apache-2.0)**, relocated under `io.pjacoco.shaded.*`. Each
> component stays under its own license (it is NOT relicensed as MIT) and its original notices
> (`about.html`, `META-INF/NOTICE`, …) are preserved inside the jar. Full details in
> [`THIRD-PARTY-LICENSES.md`](THIRD-PARTY-LICENSES.md). (Datadog `dd-trace-java`: **technique borrowed,
> no code used**.)
