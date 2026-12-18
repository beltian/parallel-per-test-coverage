# v3.0.0 좌표 전환 요구사항명세
> 출처(design spec): docs/superpowers/specs/2026-12-18-v3-testseam-coordinates-design.md
> 완료 정의(DoD): 아래 Must 요구사항이 모두 검증 레벨대로 통과 + 기존 전 스위트 무회귀.
> 배포 자체(태그·Central·Plugin Portal)는 이 명세의 PR 범위 밖이며 Baek 승인 뒤 수행한다.

### REQ-V3-001 — 새 groupId로 퍼블리시
- 유형: Functional / 우선순위: Must
- 수용기준: Given 3.0.0 빌드, When `publishToMavenLocal`/`mvn install`, Then agent·testkit 4종·maven-plugin이
  `dev.testseam.pjacoco:<기존 artifactId>:3.0.0`으로 설치된다.
- 검증 레벨: build + 로컬 저장소 확인

### REQ-V3-002 — 새 Gradle plugin id
- 유형: Functional / 우선순위: Must
- 수용기준: Given `plugins { id("dev.testseam.pjacoco") }`, When 빌드, Then 플러그인이 적용되고
  `dev.testseam.pjacoco:pjacoco-agent:<버전>`을 agent로 해석한다.
- 검증 레벨: gradle-plugin functional test (TestKit)

### REQ-V3-003 — maven-plugin이 새 좌표의 agent를 쓴다
- 유형: Functional / 우선순위: Must
- 수용기준: Given maven-plugin 3.0.0, When `prepare-agent`, Then `dev.testseam.pjacoco:pjacoco-agent`를 해석해
  `pjacoco.argLine`을 설정한다.
- 검증 레벨: maven-plugin 빌드 + 소비자 프로젝트 E2E

### REQ-V3-004 — 옛 좌표 relocation POM 6종
- 유형: Functional / 우선순위: Must
- 수용기준: Given `:legacy-relocation`, When `check`와 staging 퍼블리시, Then 6개 POM이
  groupId `io.github.beltian.pjacoco`, `packaging=pom`, relocation → `dev.testseam.pjacoco:<같은 artifactId>:<같은 버전>`
  이며, 어긋나면 `check`가 실패한다.
- 검증 레벨: build task(verifyRelocationPoms) + 변이 확인

### REQ-V3-005 — 옛 좌표로 선언한 소비자가 새 좌표로 해석
- 유형: Functional / 우선순위: Must
- 수용기준: Given 새 artifact와 relocation POM이 있는 저장소, When Maven/Gradle 소비자가
  `io.github.beltian.pjacoco:pjacoco-testkit-junit5:3.0.0`(및 maven-plugin)을 선언, Then
  `dev.testseam.pjacoco` jar가 해석되고 빌드가 성공한다(Maven은 relocation 경고).
- 검증 레벨: 로컬 E2E (Maven 3.9, Gradle 8.10)

### REQ-V3-006 — relocation POM 서명
- 유형: Non-functional / 우선순위: Must
- 수용기준: Given 서명 키, When relocation 퍼블리시, Then 6개 `.pom.asc`가 생기고 bundle에 포함된다.
- 검증 레벨: 임시 키로 로컬 확인 + release.yml의 개수 검사

### REQ-V3-007 — 계정별 토큰 분리와 사전 실패
- 유형: Operational / 우선순위: Must
- 수용기준:
  - 라이브러리·maven-plugin 업로드는 `CENTRAL_TESTSEAM_*`, relocation 업로드는 `MAVEN_CENTRAL_*`를 쓴다.
  - Given beltian 토큰만 있고 testseam 토큰이 없음, When release 실행, Then 태그 생성 전에 실패한다.
  - `publish-retry.yml`은 메이저 ≥3이면 testseam 토큰을 쓴다.
- 검증 레벨: workflow 리뷰 + YAML 파싱

### REQ-V3-008 — 문서와 마이그레이션 안내
- 유형: Documentation / 우선순위: Must
- 수용기준: README(ko/en)·samples·PUBLISHING·RELEASING의 현재 좌표가 모두 `dev.testseam.pjacoco`이고,
  README에 `#migrating-from-2x` 앵커로 2.x→3.x 표, relocation 동작, 옛 plugin id가 2.1.0에서 멈춘다는 점,
  옛/새 좌표 혼용 시 중복 클래스 경고가 있다.
- 검증 레벨: 문서 리뷰 + `grep`(현재 좌표 잔존 없음)

### REQ-V3-009 — 무회귀
- 유형: Non-functional / 우선순위: Must
- 수용기준: 기존 전 모듈 test·functional test·샘플 빌드가 좌표 교체 뒤에도 통과한다.
- 검증 레벨: `./gradlew build`, maven-plugin `mvn verify`, CI
