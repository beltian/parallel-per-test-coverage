# 서블릿 필터 체인 진입점 위빙 및 미등록 트레이서 키의 Baggage 폴백 설계

- **작성일:** 2026-12-12
- **베이스 브랜치:** `feat/micrometer-b3-baggage` (`9b3a9bc`) → 작업 브랜치 `feat/servlet-filter-baggage`
- **상태:** Revised (교차 리뷰 2종 반영 완료 — `Claude Sonnet 5.5 High` + 독립 설계 리뷰어)
- **관련 문서:**
  - `docs/superpowers/specs/2026-06-19-trace-context-per-test-coverage-design.md`
  - `docs/superpowers/decisions/2026-06-19-deactivate-clear-semantics.md`
  - `docs/superpowers/specs/2026-08-03-micrometer-b3-baggage-design.md`

---

## 1. 배경과 문제

현재 `ServletInboundActivator` + `ServletAdvice`에는 실전 Spring Boot 3 (`micrometer-tracing-bridge-brave`, Spring Security, OTel javaagent) 환경에서 세 가지 구조적 문제가 있다.

1. **트레이서 활성 앱의 strict/lenient baggage 모드 파손**
   - `Bootstrap`은 Brave/OTel scope weave를 `traceKeyAutoCreate=true`일 때만 설치하지만, `ServletAdvice.activate()`는 옵션과 무관하게 항상 `OtelTestIdSource` → `BraveTestIdSource`를 먼저 조회한다.
   - `micrometer-tracing-bridge-brave`가 클래스패스에 있으면 `ServerHttpObservationFilter`가 연 Brave 스코프로 인해 `BraveTestIdSource`가 non-null `traceId`를 반환하고, `if (key == null)` baggage 폴백이 스킵된다.
   - 결과적으로 기본 모드(`traceKeyAutoCreate=false`, strict)에서는 등록되지 않은 `traceId`가 `reg.active(traceId)`에서 거부되어(`rejectedUnregistered++`) **요청 커버리지가 전량 유실**되고, `autoRegister=true`(lenient)에서는 테스트가 보낸 `test.id` 대신 랜덤 `<traceId>.exec`가 생성된다.
2. **트레이서 모드(`traceKeyAutoCreate=true`) + OTel javaagent-only 앱의 컨텍스트 덮어쓰기**
   - 앱 클래스패스에 unshaded `io.opentelemetry.api.trace.Span`이 없으면 OTel javaagent가 붙어 있어도 `OtelTestIdSource`가 `ClassNotFoundException`으로 `null`을 반환한다.
   - `traceKeyAutoCreate=true`에서 `OtelAttachAdvice`가 이미 `CoverageContext`에 OTel `traceId` store를 바인딩했음에도, `ServletAdvice`가 baggage 폴백으로 떨어져 `fallbackActivations`를 증가시키고 `CoverageContext`를 덮어쓸 수 있다.
3. **서블릿 필터 체인 커버리지 누락 (`HttpServlet.service` 단일 훅 한계)**
   - `ServletInboundActivator`가 `HttpServlet#service(ServletRequest, ServletResponse)`만 위빙하므로, 그 앞단에서 실행되는 `JwtAuthenticationFilter` 등 Spring Security 필터 체인과 커스텀 `Filter`/`OncePerRequestFilter` 코드가 측정 대상에서 제외된다.
   - 인증/인가 실패(401/403)처럼 필터에서 조기 응답하고 `HttpServlet.service`에 도달하지 않는 경로는 0% 커버리지가 되며, `service()` 종료 후 `ServletAdvice.deactivate()`가 무조건 `CoverageContext.clear()`를 호출해 필터 후처리 프로브도 유실된다(`2026-06-19-deactivate-clear-semantics.md`에 기록된 기존 한계).

---

## 2. 목표 / 비목표

### 목표
1. **`traceKeyAutoCreate=false`에서 미등록 트레이서 키 → baggage `test.id` 폴백**: 등록된 store가 없는 트레이서 키 때문에 baggage 경로(`baggage`, `test.id`, `baggage-test.id`)가 차단되지 않도록 한다.
2. **`traceKeyAutoCreate=true` 경계 방어**:
   - 이미 scope weave(`OtelAttachAdvice` / `BraveScopeEnterAdvice`)가 바인딩한 `CoverageContext`를 `ServletAdvice`가 baggage 폴백으로 덮어쓰지 않고 보존한다.
   - `FilterChain` 최외곽 진입(`ServerHttpObservationFilter` 이전)에서 baggage 폴백을 조기 수행해 pre-filter=`test.id` / post-filter=`traceId`로 커버리지가 분할되는 현상을 막는다.
3. **서블릿 필터 체인 진입점 계측**: `javax.servlet.FilterChain` / `jakarta.servlet.FilterChain`의 `doFilter(ServletRequest, ServletResponse)`와 기존 `HttpServlet#service(ServletRequest, ServletResponse)` 양쪽에 **공유 재진입 깊이 카운터** 기반 어드바이스를 적용한다.
4. **기존 불변식 무회귀**:
   - 핫패스(`CoverageBridge.recordCoverage`) 무변경 (`HotPathGuardTest` 통과).
   - 최외곽 요청 종료 시 무조건 `CoverageContext.clear()` 유지 (`ThreadReuseTest`, `2026-06-19-deactivate-clear-semantics.md`).
   - REQ-MM-006 유지 (`traceKeyAutoCreate=true`여도 baggage 유래 키는 auto-create 불가, `reg.active()` 계약 준수).
   - `ServletAdvice.activate(Object)` / `ServletAdvice.deactivate()` 단위 테스트 직접 호출 호환성 유지.

### 비목표 및 알려진 한계
- **`OtelTestIdSource`의 shaded OTel API 직접 리플렉션**: 트레이서 모드에서는 `OtelAttachAdvice` + `CoverageContext.get() != null` 보존으로 해결하고, 비-트레이서 모드에서는 baggage 폴백이 의도된 동작이다.
  - *알려진 한계*: OTel javaagent-only + `traceKeyAutoCreate=true`에서 컨테이너가 첫 `FilterChain` 종료 후 동일 OTel 스코프 안에서 `/error` 재디스패치를 수행하면, 첫 최외곽 `exitRequest()`가 스레드풀 위생을 위해 `CoverageContext`를 clear했으므로 `/error` 디스패치에서는 `OtelAttachAdvice`가 재발화하지 않아 `/error` 경로가 미귀속되거나 baggage로 폴백될 수 있다(스레드풀 위생 불변식 우선).
- **`traceKeyAutoCreate=true` + 트레이서 부재 앱의 필터 조기 401**: 트레이서 모드에서는 pre-observation 분할 방지를 위해 `FilterChain` 진입 시 baggage 폴백을 보류하므로, 트레이서가 없는 앱에 `traceKeyAutoCreate=true`를 켠 상태에서 필터가 `HttpServlet.service` 전에 조기 401 반환하면 필터 프로브는 기록되지 않는다(단, `baggageChecked=false`이므로 거짓 `missingTestIdInbound`도 발생하지 않는다).
- **`traceKeyAutoCreate=true` + Brave에서 `ServerHttpObservationFilter`보다 먼저 실행되는 커스텀 필터**: Brave 스코프는 `ServerHttpObservationFilter`에서 열리므로 그 이전 필터 프로브는 트레이서 모드에서 미귀속된다(Spring Security `FilterChainProxy` 등 일반 앱 필터는 모두 `ServerHttpObservationFilter` 이후에 실행되므로 정상 귀속).
- 컨테이너 전용 Valve(`org.apache.catalina.Valve`)나 WebFlux/Netty 계측.
- 신규 에이전트 옵션 추가(기존 옵션 조합만으로 자동 정합 동작).

---

## 3. 대안 검토 (Alternatives Considered)

1. **`!traceKeyAutoCreate`일 때 `ServletAdvice`에서 트레이서 소스를 아예 건너뛰는 안**
   - *장점*: 구현이 단순하고 `Bootstrap`의 scope weave 게이트와 대칭.
   - *기각 이유*: `traceKeyAutoCreate=false`(strict)에서 테스트 하네스가 알려진 `traceId`를 `/__coverage__/test/start?testId=<traceId>`로 명시 등록하고 baggage 헤더 없이 호출하는 경우를 깨뜨린다. `reg.peek(tracerKey)` 후 미등록 시 폴백하는 방식은 그 케이스를 보존하면서 미등록/lenient 문제를 똑같이 깔끔하게 해결한다.
2. **`Filter#doFilter` 전체 위빙**
   - *기각 이유*: Spring Boot 앱에 등록된 수십 개 필터 구현체를 모두 재변환하고 매 필터마다 진입한다. `FilterChain#doFilter`는 컨테이너별 1~2개 구현체(`ApplicationFilterChain`, Jetty `Chain`/`CachedChain`, Undertow `FilterChainImpl`, Spring Security `VirtualFilterChain`)만 위빙하면 모든 필터 전/후처리를 포괄한다.
3. **컨테이너별 클래스명 하드코딩 (`ApplicationFilterChain` 등) 또는 `HttpServlet#service` 제거**
   - *기각 이유*: 컨테이너별 내부 클래스명(Jetty 9/11/12, Undertow, Tomcat, Spring Security) 변동에 취약하며, Jetty 등은 등록 필터가 0개일 때 `FilterChain`을 타지 않고 `HttpServlet.service`를 직접 호출한다. `FilterChain` + `HttpServlet` 이중 훅에 `RequestFrame`을 공유하는 구조가 컨테이너 독립적이며 가장 견고하다.

---

## 4. 상세 설계

### 4.1 `TestStoreRegistry` 확장
- `public boolean isTraceKeyAutoCreate()` getter 추가 (기존 `private final boolean traceKeyAutoCreate` 노출).
- `peek(String)` / `active(String)` / `forCoverageKey(String)` 기존 시그니처와 의미는 변경하지 않는다.

### 4.2 모드 × 트레이서 × 요청 라이프사이클 매트릭스

| `traceKeyAutoCreate` | 트레이서 상태 | 요청 경로 | `FilterChain` 최외곽 진입 | `HttpServlet.service` 진입 | 결과 키 / 메트릭 |
|---|---|---|---|---|---|
| `false` (strict/lenient) | Brave/OTel 활성(미등록 키) | 필터 → 서블릿 | `peek(tracer)=null` → baggage 조회 → `active(baggage)` | `activated` 단축 반환 | **baggage `test.id`** (필터 전/후 + 서블릿 100% 귀속, `rejectedUnregistered=0`) |
| `false` (strict/lenient) | Brave/OTel 활성(미등록 키) | 필터 조기 401 | `peek(tracer)=null` → baggage 조회 → `active(baggage)` | 미도달 | **baggage `test.id`** (401 필터 코드 100% 귀속) |
| `false` (strict) | Brave/OTel 활성(**사전 등록된** traceId) | 필터 → 서블릿 | (ObservationFilter 이전이면) 미바인딩, baggage 미일치 | `peek(tracer)!=null` → 바인딩 | **사전 등록 `traceId`** (컨트롤러 귀속, `rejected`로 차단 안 됨) |
| `false` (strict/lenient) | Brave/OTel 활성(미등록), **baggage 없음** | 필터 → 서블릿 | `peek(tracer)=null`, baggage=null (`baggageChecked=true`) | tracer 재확인(여전히 미등록) | strict: `missingTestIdInbound=1`, `rejectedUnregistered=0` / lenient: 랜덤 `<traceId>.exec` 미생성 (의도된 변경) |
| `true` | Brave 활성 (`ServerHttpObservationFilter`) | 필터 → 서블릿 / 필터 401 | `allowBaggage=false` (분할 방지) → ObservationFilter가 Brave 스코프 오픈(`BraveScopeEnterAdvice` 바인딩) | `CoverageContext!=null` 보존, 내부 exit clear 안 함 | **`traceId`** (ObservationFilter 이후 필터 401 포함 전/후 + 서블릿 + `@Async`, `fallbackActivations=0`) |
| `true` | OTel javaagent-only (앱에 OTel API 없음) | 필터 → 서블릿 | `OtelAttachAdvice`가 이미 바인딩 → `CoverageContext!=null` 보존 | `activated` 단축 반환 | **OTel `traceId`** (`fallbackActivations=0`, baggage 덮어쓰기 없음) |
| `true` | 트레이서 부재 (REQ-MM-006) | 필터 → 서블릿 | `allowBaggage=false` | `allowBaggage=true` → `active(baggage)` (auto-create 금지) | 등록된 baggage만 바인딩; 미등록 시 `rejectedUnregistered=1` |
| `true` | 트레이서 부재 | 필터 조기 401 | `allowBaggage=false` (`baggageChecked=false`) | 미도달 | 필터 미귀속, `baggageChecked=false`이므로 거짓 `missingTestIdInbound` 없음 |

#### 의도된 회계 변경 (`traceKeyAutoCreate=false` + 미등록 트레이서 키 + baggage 없음)
- 기존에는 `forCoverageKey` → `active(traceId)`를 호출해 strict에서는 `rejectedUnregistered++` + `"unregistered testId=<traceId>"` 경고가 찍히고, lenient(`autoRegister=true`)에서는 `<randomTraceId>.exec`가 생성되었다.
- 변경 후 `traceKeyAutoCreate=false`에서는 `peek(tracerKey)`를 사용하므로, 트레이서 모드가 꺼진 앱의 미태깅 요청(예: `/actuator/health`)은 strict에서 `missingTestIdInbound`로 집계되고 lenient에서 랜덤 `<traceId>.exec`를 만들지 않는다. 트레이서 키 기반 자동 생성은 `traceKeyAutoCreate=true` 옵션의 전담 계약으로 일치시킨다.
- 후속 문서 정합: 구현 완료 시 `docs/superpowers/specs/2026-08-03-micrometer-b3-baggage-design.md` §4.6 및 `MmDistributedFieldE2E` Javadoc의 "트레이서 활성 앱에서는 폴백 도달 불가" 표현이 `traceKeyAutoCreate=true` 한정임을 함께 갱신한다.

### 4.3 `ServletAdvice` 키 해석 (`activateInternal`)

모든 `frame` 필드 접근은 `if (frame != null)`로 null-safe 처리한다(`activate(Object)` 직접 호출 시 `frame == null`).

1. **트레이서 모드 기존 바인딩 보존**:
   - `if (reg.isTraceKeyAutoCreate() && CoverageContext.get() != null)`:
     - `if (frame != null) frame.activated = true;`
     - 즉시 반환 (`OtelAttachAdvice`/`BraveScopeEnterAdvice` 바인딩 보존, `fallbackActivations` 미증가).
2. **트레이서 소스 조회 (`OtelTestIdSource` → `BraveTestIdSource`)**:
   - `String tracerKey = new CoverageKeyResolver(traceSources).resolve();`
   - `tracerKey != null`일 때:
     - `TestStore store = reg.isTraceKeyAutoCreate() ? reg.forCoverageKey(tracerKey) : reg.peek(tracerKey);`
     - `if (store != null)` → `CoverageContext.set(store); if (frame != null) frame.activated = true; return;`
     - `store == null`이면 baggage 폴백 단계로 fall-through.
3. **Baggage 헤더 폴백 (W3C `baggage` → `test.id` → `baggage-test.id`)**:
   - 조건: `allowBaggage && (frame == null || !frame.baggageChecked)`
   - `if (frame != null) frame.baggageChecked = true;`
   - `String local = fallbackTestId(request);`
   - `local != null`이면:
     - `metrics.fallbackActivations.incrementAndGet()` (REQ-019 불변식)
     - `TestStore store = reg.active(local)` (REQ-MM-006 불변식: baggage 키는 auto-create 금지)
     - `store != null` → `CoverageContext.set(store); if (frame != null) frame.activated = true;`
     - `store == null` → `if (frame != null) frame.rejected = true;`
     - 반환.
4. **미해결 요청 처리**:
   - `if (CoverageContext.get() != null)` → `if (frame != null) frame.activated = true; return;` (MockMvc 등 인프로세스 컨텍스트 보존).
   - `if (reportMissing && reg.hasActive())` → `reportMissingTestId()`.

### 4.4 서블릿 재진입(Re-entrancy) 프레임 및 예외 안전성

- `private static final ThreadLocal<RequestFrame> FRAME = new ThreadLocal<RequestFrame>();`
  - 요청 스레드 로컬이며 async 워커 스레드로 전파하지 않는다(async는 `TraceScopeBridge`가 담당).
- `RequestFrame` 필드:
  - `int depth` — 현재 요청 스레드의 중첩 깊이
  - `boolean activated` — `TestStore` 바인딩 또는 기존 컨텍스트 확인 완료
  - `boolean rejected` — strict 미등록 baggage 거부 1회 발생 (`exitRequest`에서 `missingTestIdInbound` 억제 전용)
  - `boolean baggageChecked` — baggage 헤더를 실제로 평가함 (중복 파싱 방지 + `exitRequest` 거짓 missing 방지)
  - `boolean hadActiveStoreAtEntry` — 최외곽 진입 시점의 `reg.hasActive()` 스냅샷
- **우븐 어드바이스 호출 진입점 (`public static` 필수 — ByteBuddy가 타 패키지 컨테이너 클래스에 인라인하므로 public이어야 `IllegalAccessError`가 나지 않음)**:
  - `public static void enterFilterChain(Object request)` → `enterFrame(request, false)`
  - `public static void enterServlet(Object request)` → `enterFrame(request, true)`
  - `enterFrame(Object request, boolean isServlet)`:
    - 전체 본문을 `try { ... } catch (Throwable ignored) {}`로 감싼다(REQ-003).
    - **가장 먼저** `frame` 생성 및 `frame.depth++`를 수행해(어떤 null 체크나 예외보다 먼저) `enter`/`exit` 깊이 균형을 보장한다.
    - `outermost` 시점에 `TestStoreRegistry reg = registry; frame.hadActiveStoreAtEntry = (reg != null && reg.hasActive());` 스냅샷.
    - `if (frame.activated) return;` — `frame.rejected`에서는 단축 반환하지 **않는다**(중간 필터 `ServerHttpObservationFilter`가 연 사전 등록 `traceId`를 `enterServlet`에서 잡을 수 있어야 하며, baggage 중복 파싱은 `frame.baggageChecked`가 이미 차단한다).
    - `if (!outermost && CoverageContext.get() != null) { frame.activated = true; return; }` — 중간 필터의 scope weave 바인딩 즉시 인식.
    - `if (outermost || isServlet)`:
      - `TestStoreRegistry reg = registry;`
      - `boolean allowBaggage = isServlet || (reg != null && !reg.isTraceKeyAutoCreate());`
      - `activateInternal(request, allowBaggage, /* reportMissing= */ false, frame);`
- **우븐 어드바이스 호출 종료점 (`public static`)**:
  - `public static void exitRequest()`:
    - 전체 본문을 `try { ... } catch (Throwable ignored) {}`로 감싼다.
    - `RequestFrame frame = FRAME.get();`
    - `if (frame == null || frame.depth <= 1)`:
      - `try` 블록에서 `if (frame != null && frame.baggageChecked && !frame.activated && !frame.rejected && CoverageContext.get() == null)`이고 `frame.hadActiveStoreAtEntry` (또는 `reg != null && reg.hasActive()`)이면 `reportMissingTestId()` 1회 호출.
      - **`finally`에서 반드시 `FRAME.remove()` 및 `deactivate()`(`CoverageContext.clear()`) 실행** — 예외가 발생하거나 `frame == null`(요청 중간 재변환 등)이어도 스레드풀 위생(`ThreadReuseTest`, `2026-06-19-deactivate-clear-semantics.md`)을 보장.
    - `else`: `frame.depth--` (`CoverageContext` 유지 → 바깥 필터 후처리 프로브 보존).
- **기존 공개 정적 메서드 호환**:
  - `public static void activate(Object request)` → `activateInternal(request, true, true, null)`
  - `public static void deactivate()` → `FRAME.remove(); CoverageContext.clear();` (테스트에서 `enterFilterChain` 후 `deactivate()`만 호출해 정리해도 `FRAME` 누수 없음).
- **디스패치 단위 의미 (Forward vs Async/Error)**:
  - `RequestDispatcher.forward()`/`include()`는 같은 스레드에 중첩되므로 동일 `RequestFrame`을 공유한다.
  - 컨테이너의 `ASYNC`/`ERROR` 재디스패치는 별도 최외곽 `FilterChain` 호출로 실행되며 디스패치 단위로 활성화/정리된다(다른 워커 스레드로 이어지는 `ASYNC` 디스패치에서도 헤더 기반 커버리지가 정상 귀속됨).
  - **MockMvc / 인프로세스 테스트 스레드**: 기존에도 `HttpServlet.service` exit가 `CoverageContext.clear()`를 호출했으며, `FilterChain` 최외곽 exit도 동일 계약을 따른다(`NoFalsePositiveInThreadIT`는 `activate()`만 호출해 무회귀).

### 4.5 `ServletInboundActivator`, `FilterChainAdvice`, `header()` 리플렉션 보강

- **신규 어드바이스 클래스**: `io.pjacoco.agent.inbound.servlet.FilterChainAdvice`
  - `@Advice.OnMethodEnter(suppress = Throwable.class)` → `ServletAdvice.enterFilterChain(request)`
  - `@Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)` → `ServletAdvice.exitRequest()`
- **기존 `ServletAdvice` 어드바이스 어노테이션 갱신**:
  - `@Advice.OnMethodEnter(suppress = Throwable.class)` → `enterServlet(request)`
  - `@Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)` → `exitRequest()`
- **`ServletInboundActivator.install(Instrumentation)`**:
  - 기존 `HttpServlet#service(ServletRequest, ServletResponse)` 변환을 유지한다.
  - `FilterChain#doFilter(ServletRequest, ServletResponse)` 변환은 별도 best-effort `try/catch (Throwable)` 블록(또는 독립 `AgentBuilder`)으로 설치해, 예상치 못한 클래스로더 오류가 나도 기존 `HttpServlet` 훅을 훼손하지 않는다.
  - `FilterChain` `AgentBuilder` 설정:
    - `.ignore(...)`: JDK/에이전트/합성 클래스 제외 — `nameStartsWith("java.").or(nameStartsWith("jdk.")).or(nameStartsWith("sun.")).or(nameStartsWith("com.sun.")).or(nameStartsWith("io.pjacoco.")).or(nameStartsWith("org.jacoco.")).or(nameStartsWith("net.bytebuddy.")).or(nameStartsWith("org.objectweb.asm.")).or(isSynthetic())` (`javax.`/`jakarta.`는 제외하지 않음!)
    - 타입 매처: `failSafe(hasSuperType(named("javax.servlet.FilterChain").or(named("jakarta.servlet.FilterChain")))).and(not(isInterface()))`
    - 메서드 매처: `named("doFilter").and(not(isAbstract())).and(not(isBridge())).and(takesArguments(2)).and(takesArgument(0, named("javax.servlet.ServletRequest").or(named("jakarta.servlet.ServletRequest")))).and(takesArgument(1, named("javax.servlet.ServletResponse").or(named("jakarta.servlet.ServletResponse"))))`
    - 어드바이스: `Advice.to(FilterChainAdvice.class)`
- **헤더 리플렉션 1회 해석 (`ServletAdvice.resolveGetHeaderMethod`)**:
  - `fallbackTestId(Object request)` 진입 시 `getHeader(String)` 메서드를 **요청당 1회만** 해석해 3종 헤더(`baggage`, `test.id`, `baggage-test.id`) 조회에 재사용한다.
  - 해석 순서:
    1. `ClassLoader cl = request.getClass().getClassLoader();`
    2. `cl != null`이면 `jakarta.servlet.http.HttpServletRequest`, `javax.servlet.http.HttpServletRequest` 순으로 `Class.forName(name, false, cl)` 후 **`iface.isInstance(request)`**가 참이면 `iface.getMethod("getHeader", String.class)` 반환(이중 네임스페이스 안전 + package-private/익명 `HttpServletRequestWrapper`에서 `IllegalAccessException` 방지).
    3. 폴백: `request.getClass().getMethod("getHeader", String.class)` (Mockito 스텁, 커스텀 테스트 객체, `cl == null` 케이스 처리).

---

## 5. 검증 계획

### 5.1 단위 테스트 (`:agent:test`)
신규 `ServletAdviceFallbackAndReentrancyTest` + 기존 스위트 무회귀(`ThreadReuseTest`, `BaggageHeadersTest`, `StoreCreationRuleIT`, `HotPathGuardTest`, `ServletAdviceTest`):
1. `traceKeyAutoCreate=false` + strict + 활성 tracer + 등록된 baggage 3종(`baggage`, `test.id`, `baggage-test.id`) → `rejectedUnregistered=0`, baggage store 바인딩, `fallbackActivations=1`.
2. `traceKeyAutoCreate=false` + lenient(`autoRegister=true`) + 활성 tracer + baggage `test.id=T1` → `T1` store 생성, tracer 키 store 미생성.
3. `traceKeyAutoCreate=false` + strict + 사전 등록된 tracer 키(`/test/start?testId=<traceId>`) → tracer 키 우선 바인딩, `fallbackActivations=0`.
4. `traceKeyAutoCreate=false` + strict + 미등록 tracer 키 + **baggage 없음** (다른 store 활성) → `rejectedUnregistered=0`, `missingTestIdInbound=1` (의도된 회계 변경 고정).
5. `traceKeyAutoCreate=false` + lenient + 미등록 tracer 키 + **baggage 없음** → 랜덤 `<traceId>` store 미생성.
6. `traceKeyAutoCreate=false` + strict + 미등록 baggage + 중첩 `enterFilterChain` → `enterServlet` → `exitRequest` → `rejectedUnregistered=1`, `fallbackActivations=1`, `missingTestIdInbound=0`.
7. `traceKeyAutoCreate=false` + strict + 미등록 baggage(외곽 필터) + 중간 필터에서 열린 **사전 등록 tracer 키**(C2 시나리오) → `enterServlet`에서 사전 등록 tracer 키 바인딩 성공.
8. `traceKeyAutoCreate=true` + 이미 바인딩된 `CoverageContext`(OTel `OtelAttachAdvice` 시뮬레이션) + `OtelTestIdSource` null + baggage 헤더 → 기존 store 보존, `fallbackActivations=0`.
9. `traceKeyAutoCreate=true` + `enterFilterChain` 최외곽(트레이서 미오픈) + baggage 헤더 → 중간에 `CoverageContext` 바인딩(Brave `ServerHttpObservationFilter` 시뮬레이션) → `enterServlet`/내부 exit 후에도 컨텍스트 유지 → 최외곽 exit에서만 clear, `fallbackActivations=0`, `missingTestIdInbound=0`.
10. `traceKeyAutoCreate=true` + 트레이서 부재 + `enterFilterChain` → `enterServlet` → `exitRequest`: 등록 baggage 바인딩, 미등록 baggage는 REQ-MM-006(`reg.peek == null`, `rejectedUnregistered=1`, `missingTestIdInbound=0`).
11. `traceKeyAutoCreate=true` + 트레이서 부재 + 필터 조기 401(`enterServlet` 미호출) + baggage 헤더 → 거짓 `missingTestIdInbound=0`.
12. 중첩 `enterFilterChain` × 3 → `enterServlet` → `exitRequest`(servlet) → 바깥 필터 후처리 중 `CoverageContext` 유지 → 최외곽 `exitRequest`에서만 `CoverageContext.clear()`.
13. 미태깅 요청이 중첩 필터 5개 통과 시 `missingTestIdInbound` 정확히 1회, 필터 조기 401(`enterServlet` 미호출) 시에도 `traceKeyAutoCreate=false`에서는 1회 증가 및 baggage 있을 때 정상 활성화.
14. 예외 발생·언밸런스드 `exitRequest()`(`frame == null`)·스레드 재사용(연속 2요청: 태깅 → 미태깅)에서 `FRAME`과 `CoverageContext` 누수 없음.
15. MockMvc 스타일 사전 바인딩 `CoverageContext` + `enterFilterChain` → `enterServlet` → `exitRequest` → `missingTestIdInbound=0`.
16. package-private / 익명 `HttpServletRequestWrapper` 서브클래스 및 일반 `Object`에 대한 `header()` 리플렉션 안전성.

### 5.2 통합 / Jetty E2E 테스트 (`:agent:integrationTest`, `:agent:e2eTest`, `:agent:e2eJakartaTest`)
- 기존 통합/E2E 스위트 전수 무회귀 (`MissingTestIdInboundIT`, `NoFalsePositiveInThreadIT`, `TraceConsumeFailureIT`, `TracerAbsentFallbackIT`, `BraveScopeWeaveIT`, `SpecAcceptanceE2E`, `SpecAcceptanceJakartaE2E`, `MmBaggageHeadersE2E`).
- Jetty 9.4 (`javax`, `:agent:e2eTest`) 및 Jetty 11 (`jakarta`, `:agent:e2eJakartaTest`)에 실제 `Filter`를 장착한 E2E 케이스 추가:
  - 필터 pre-processing + 서블릿 + 필터 post-processing 프로브가 동일 `<testId>.exec`에 기록됨 검증.
  - 필터 조기 401 차단(서블릿 미도달) 시 필터 401 분기 라인이 `<testId>.exec`에 기록됨 검증.

### 5.3 Boot 3 + `micrometer-tracing-bridge-brave` 실전 E2E (`e2e-mm-boot3`)
- `e2e-mm-boot3` 앱에 Jakarta `OncePerRequestFilter` (`spike.AuthHeaderFilter`, `@Order(Ordered.LOWEST_PRECEDENCE - 10)` — `ServerHttpObservationFilter` 이후 실행) + `SpikeController`에 `/secured/ping` 추가:
  - 일반 경로(`/sync`, `/async`, `/call-downstream`, `/sink`): `filterChain.doFilter`로 그대로 통과 → **기존 E2E 3종(`MmBoot3BootE2E`, `MmTracerPathE2E`, `MmDistributedFieldE2E`) 100% 무회귀**.
  - `/secured/**` 경로: `X-Auth: valid-token`이 없으면 401 조기 응답(`chain.doFilter` 미호출), 있으면 pre → controller → post 실행.
- 신규 E2E (`MmStrictBaggageAndFilterE2E`):
  1. **기본 strict 모드(`destdir=<dir>,port=0`, `traceKeyAutoCreate=false` 기본값)** + `micrometer-tracing-bridge-brave` 활성:
     - 에이전트 로그에서 ephemeral 제어 포트(`control endpoint on 127.0.0.1:<port>`) 파싱.
     - `POST /__coverage__/test/start?testId=T_AUTH_OK` → `GET /secured/ping` (`X-Auth: valid-token`, `baggage: test.id=T_AUTH_OK`) → `POST /__coverage__/test/stop?testId=T_AUTH_OK&result=passed`.
     - `T_AUTH_OK.exec`에 `AuthHeaderFilter`(pre + post 라인)와 `SpikeController` 커버리지가 모두 존재하고, 에이전트 로그에 `rejected=0` 확인.
  2. **필드 헤더 `test.id` + 필터 조기 401 차단 (`DispatcherServlet` 미도달)**:
     - `POST /__coverage__/test/start?testId=T_AUTH_401` → `GET /secured/ping` (`test.id: T_AUTH_401`, `X-Auth` 없음 → 401) → `POST /__coverage__/test/stop?testId=T_AUTH_401&result=passed`.
     - `T_AUTH_401.exec`에 `AuthHeaderFilter`의 401 조기 반환 분기 라인이 커버됨을 확인.
  3. **기존 `MmTracerPathE2E` / `MmDistributedFieldE2E` / `MmBoot3BootE2E` 무회귀** (`traceKeyAutoCreate=true`에서 `fallbackActivations=0` + 필터 포함 동작 확인).
