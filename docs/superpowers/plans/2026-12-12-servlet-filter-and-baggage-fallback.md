# 서블릿 필터 체인 진입점 위빙 및 미등록 트레이서 키의 Baggage 폴백 구현 계획

> **For agentic workers:** Follow TDD strictly (failing test first → verify failure → minimal implementation → verify pass → commit). Steps use checkbox (`- [ ]`) syntax.

**Goal:** `traceKeyAutoCreate=false`에서 미등록 트레이서 키가 baggage `test.id` 경로를 차단하지 않도록 개선하고, `FilterChain#doFilter` 진입점을 공유 재진입 깊이 카운터로 위빙해 서블릿 필터(예: `JwtAuthenticationFilter`) 전/후처리 및 조기 401 응답까지 커버리지에 포함하며, `traceKeyAutoCreate=true`에서 기존 스코프 위빙 컨텍스트 보존·분할 방어를 보장한다.

**Architecture:** `TestStoreRegistry#isTraceKeyAutoCreate()`를 노출하고, `ServletAdvice`에 요청 스레드 로컬 `RequestFrame`(깊이·활성화·거부·baggage 평가·진입 시 active 스냅샷)과 `public static` 어드바이스 진입점(`enterFilterChain`, `enterServlet`, `exitRequest`)을 도입한다. `ServletInboundActivator`는 기존 `HttpServlet#service` 훅을 유지하면서 JDK/에이전트 제외 + `failSafe(hasSuperType(FilterChain))` 기반 `FilterChainAdvice`를 독립 best-effort로 설치한다.

**Tech Stack:** Java 8 (`:agent`), ByteBuddy `AgentBuilder` / `Advice`, JUnit 5, Mockito, Jetty 9.4 (`javax`), Jetty 11 (`jakarta`), Spring Boot 3.3.5 + `micrometer-tracing-bridge-brave` (`e2e-mm-boot3`, JDK 17).

## Global Constraints
- `CoverageBridge.recordCoverage` 핫패스 무변경 (`HotPathGuardTest` SHA-256 가드 통과 필수).
- Java 8 소스/바이트코드 호환 (`:agent` 모듈, `var`/Java 9+ API 금지).
- 모든 어드바이스 및 진입점은 never-throw (`catch (Throwable)`, `@Advice(... suppress = Throwable.class)`).
- 우븐 어드바이스에서 호출되는 메서드는 반드시 `public static` (타 패키지 컨테이너 클래스 인라인 시 `IllegalAccessError` 방지).
- 최외곽 요청 종료 시 무조건 `CoverageContext.clear()` 및 `FRAME.remove()` 유지 (`ThreadReuseTest`).
- REQ-MM-006 유지 (`traceKeyAutoCreate=true`여도 baggage 유래 키는 auto-create 불가, `reg.active()` 사용).

---

### Task 1: `TestStoreRegistry.isTraceKeyAutoCreate()` + `ServletAdvice` 폴백·재진입·헤더 리플렉션 (TDD)

**Files:**
- Modify: `agent/src/main/java/io/pjacoco/agent/store/TestStoreRegistry.java`
- Modify: `agent/src/main/java/io/pjacoco/agent/inbound/servlet/ServletAdvice.java`
- Create: `agent/src/test/java/io/pjacoco/agent/inbound/servlet/ServletAdviceFallbackAndReentrancyTest.java`

**Interfaces:**
- Produces:
  - `TestStoreRegistry#isTraceKeyAutoCreate(): boolean`
  - `ServletAdvice#enterFilterChain(Object request): void` (`public static`)
  - `ServletAdvice#enterServlet(Object request): void` (`public static`)
  - `ServletAdvice#exitRequest(): void` (`public static`)
  - 기존 `ServletAdvice#activate(Object)`, `ServletAdvice#deactivate()` 호환 유지

- [ ] **Step 1: Write failing unit tests** in `ServletAdviceFallbackAndReentrancyTest.java` covering all 16 cases from Spec §5.1.
- [ ] **Step 2: Run unit test to verify RED**
  - Run: `./gradlew :agent:test --tests '*ServletAdviceFallbackAndReentrancyTest*' --no-daemon`
  - Expected: FAIL (compile error: `enterFilterChain`/`enterServlet`/`exitRequest` missing, or assertion failures).
- [ ] **Step 3: Implement minimal production code** in `TestStoreRegistry.java` and `ServletAdvice.java` per Spec §4.1, §4.3, §4.4, §4.5 (`resolveGetHeaderMethod`).
- [ ] **Step 4: Run full `:agent:test` to verify GREEN**
  - Run: `./gradlew :agent:test --no-daemon`
  - Expected: PASS (0 failures, including `HotPathGuardTest`, `ThreadReuseTest`, `BaggageHeadersTest`, `StoreCreationRuleIT`, `ServletAdviceTest`).
- [ ] **Step 5: Commit Task 1**.

---

### Task 2: `FilterChainAdvice` + `ServletInboundActivator` 위빙 및 Jetty `javax`/`jakarta` E2E (TDD)

**Files:**
- Create: `agent/src/main/java/io/pjacoco/agent/inbound/servlet/FilterChainAdvice.java`
- Modify: `agent/src/main/java/io/pjacoco/agent/inbound/servlet/ServletInboundActivator.java`
- Create: `agent/src/integrationTest/java/io/pjacoco/agent/it/FilterChainCoverageE2E.java`
- Create: `agent/src/e2eJakarta/java/io/pjacoco/agent/it/FilterChainCoverageJakartaE2E.java`

**Interfaces:**
- Consumes: `ServletAdvice#enterFilterChain(Object)`, `ServletAdvice#exitRequest()`
- Produces: `FilterChainAdvice` woven into `javax/jakarta.servlet.FilterChain#doFilter(ServletRequest, ServletResponse)`

- [ ] **Step 1: Write failing Jetty `javax` and `jakarta` filter E2E tests** (`FilterChainCoverageE2E` and `FilterChainCoverageJakartaE2E`) using `TargetService` (`greet(true)` pre-filter, `greet(false)` post-filter, `classify(-5)` on 401 early-return without reaching servlet).
- [ ] **Step 2: Run `:agent:e2eTest` and `:agent:e2eJakartaTest` to verify RED**
  - Expected: FAIL — filter pre/post lines and 401 early-return line are NOT covered because only `HttpServlet.service` is woven.
- [ ] **Step 3: Create `FilterChainAdvice.java` and update `ServletInboundActivator.java`** with isolated best-effort `FilterChain` `AgentBuilder` (`.ignore(...)` excluding JDK/agent/synthetic, `failSafe(hasSuperType(...)).and(not(isInterface()))`, `named("doFilter").and(not(isAbstract())).and(not(isBridge()))...`).
- [ ] **Step 4: Run `:agent:test :agent:integrationTest :agent:e2eTest :agent:e2eJakartaTest`**
  - Expected: PASS (0 failures across all 4 tasks).
- [ ] **Step 5: Commit Task 2**.

---

### Task 3: Boot 3 + `micrometer-tracing-bridge-brave` 실전 E2E (`e2e-mm-boot3`) + 문서 정합 (TDD)

**Files:**
- Create: `e2e-mm-boot3/app/src/main/java/spike/AuthHeaderFilter.java`
- Modify: `e2e-mm-boot3/app/src/main/java/spike/SpikeController.java` (add `/secured/ping`)
- Create: `e2e-mm-boot3/src/test/java/io/pjacoco/e2emm/MmStrictBaggageAndFilterE2E.java`
- Modify: `docs/superpowers/specs/2026-08-03-micrometer-b3-baggage-design.md` (§4.6 wording update)
- Modify: `e2e-mm-boot3/src/test/java/io/pjacoco/e2emm/MmDistributedFieldE2E.java` (Javadoc note aligning with new `traceKeyAutoCreate=false` fallback behavior)

- [ ] **Step 1: Add `AuthHeaderFilter` (scoped 401 on `/secured/**` only, explicit `@Order(Ordered.LOWEST_PRECEDENCE - 10)`) + `/secured/ping` + `MmStrictBaggageAndFilterE2E`**.
- [ ] **Step 2: Build agent + testkit jars and run `e2e-mm-boot3` tests**
  - Run:
    ```bash
    ./gradlew --no-daemon :agent:shadowJar :testkit-core:jar :testkit-restassured:jar
    (cd e2e-mm-boot3 && ../gradlew --no-daemon test)
    ```
  - Expected: PASS (`MmStrictBaggageAndFilterE2E`, `MmBoot3BootE2E`, `MmTracerPathE2E`, `MmDistributedFieldE2E` all green).
- [ ] **Step 3: Update §4.6 doc / Javadoc alignment** and commit Task 3.

---

### Task 4: 최종 전체 검증 및 다중 모델 코드 리뷰

- [ ] Run full verification suite in worktree (`:agent:test`, `:agent:integrationTest`, `:agent:e2eTest`, `:agent:e2eJakartaTest`, `e2e-mm-boot3`).
- [ ] Run cross-model code review on `git diff feat/micrometer-b3-baggage..HEAD` (`code-review-external.sh` + independent code-reviewer subagent).
- [ ] Triage and fix any CRITICAL/IMPORTANT findings, re-verify all tests green, and report final summary with evidence.
