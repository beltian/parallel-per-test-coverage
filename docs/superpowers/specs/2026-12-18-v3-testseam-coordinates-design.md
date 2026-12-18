# v3.0.0 좌표 전환 설계: `io.github.beltian.pjacoco` → `dev.testseam.pjacoco`

> 요구사항명세: docs/superpowers/requirements/2026-12-18-v3-testseam-coordinates-requirements.md
> 배경: 우산 이름 testseam 확보(2026-12-18). testseam.dev 도메인(Route 53), GitHub org `testseam`,
> 저장소 이전(`testseam/pjacoco`), Central namespace `dev.testseam`(새 Central 계정, DNS TXT 검증) 완료.

## 1. 바뀌는 좌표

| 항목 | 2.x | 3.0.0 |
|---|---|---|
| Maven groupId (agent, testkit 4종, maven-plugin) | `io.github.beltian.pjacoco` | `dev.testseam.pjacoco` |
| artifactId | `pjacoco-agent`, `pjacoco-testkit`, `-junit5`, `-junit4`, `-restassured`, `pjacoco-maven-plugin` | 그대로 |
| Gradle plugin id | `io.github.beltian.pjacoco` | `dev.testseam.pjacoco` |
| Maven `pluginGroups` | `io.github.beltian.pjacoco` | `dev.testseam.pjacoco` |
| Java 패키지 `io.pjacoco.*` | — | 그대로(소스 호환) |
| POM developer id | `beltian` | `baekchangjoon` (이름 동일) |

좌표가 바뀌는 것은 소비자 빌드 스크립트를 깨는 변경이라 메이저 버전(3.0.0)으로 낸다. 코드 동작 변경은 없다.

## 2. 옛 좌표 처리: relocation POM

- 새 모듈 `:legacy-relocation`이 옛 groupId 아래 6개 artifactId에 대해 **POM-only** 퍼블리케이션을 만든다.
  각 POM은 `packaging=pom`, `<distributionManagement><relocation>`으로
  `dev.testseam.pjacoco:<같은 artifactId>:<같은 버전>`을 가리킨다.
- 버전은 프로젝트 버전을 따른다. 따라서 **3.x 릴리스마다** 옛 좌표에도 같은 버전의 relocation이 올라간다
  (기본값). 옛 좌표로 `3.0.1`을 적어도 해석된다.
- 업로드는 `io.github.beltian` namespace를 가진 **beltian Central 계정**으로 한다(namespace별로 계정이 달라서).
- 검증: Maven 3.9, Gradle 8.10에서 옛 좌표로 선언한 의존성과 maven-plugin이 새 좌표로 해석되고
  relocation 경고가 뜨는 것을 로컬 파일 저장소로 확인(2026-12-18).

대안과 기각 이유:
- relocation 없이 공지만: Central 3개월 다운로드 1.1K, unique source 156 — 업그레이드하는 사람이
  옛 좌표로 3.x를 찾다 실패한다.
- 3.0.0 한 번만 relocation: 이후 버전에서 같은 실패가 반복된다. 비용이 CI 한 단계라 매 릴리스로 정했다.

## 3. Gradle Plugin Portal

- 새 id `dev.testseam.pjacoco`를 같은 Plugin Portal 계정·API key로 올린다.
- Portal 규칙: plugin id와 Maven group은 같은 prefix를 공유해야 하고, group이나 id가 바뀌면 수동 승인을 다시 거친다.
  커스텀 도메인 prefix는 관리자가 보내주는 DNS TXT 레코드로 소유를 증명한다
  (<https://plugins.gradle.org/docs/publish-plugin>). → testseam.dev(Route 53)에 TXT를 추가.
- Plugin Portal에는 plugin id relocation이 없다. 옛 id `io.github.beltian.pjacoco`는 2.1.0에서 멈춘다.
  README에 마이그레이션 안내를 둔다.

## 4. 릴리스 파이프라인 (`release.yml`, `publish-retry.yml`)

| 단계 | Central 계정 | secrets |
|---|---|---|
| 라이브러리 bundle `pjacoco-$VERSION`, maven-plugin | testseam | `CENTRAL_TESTSEAM_USERNAME`/`PASSWORD` (신규) |
| relocation bundle `pjacoco-relocation-$VERSION` | beltian | `MAVEN_CENTRAL_USERNAME`/`PASSWORD` (기존 유지) |
| Plugin Portal | — | `GRADLE_PUBLISH_KEY`/`SECRET` (기존) |
| 서명 | — | `SIGNING_KEY`/`SIGNING_PASSWORD` (기존) |

- 기존 secret 이름 `MAVEN_CENTRAL_*`의 의미를 바꾸지 않고(=beltian), 새 계정용 이름을 따로 둔다.
  이전 후에도 secret은 저장소에 남으므로 Baek이 할 일은 새 토큰 등록 하나로 줄어든다.
- 안전장치: beltian 토큰만 있고 testseam 토큰이 없으면 **태그를 만들기 전에** 실패한다.
- 모든 Central 업로드는 `USER_MANAGED`. Portal에서 testseam 쪽을 먼저 Publish하고, 라이브된 뒤
  relocation을 Publish한다(relocation이 먼저 공개되면 존재하지 않는 좌표를 가리킴).
- `publish-retry.yml`은 버전 메이저가 3 이상이면 testseam 토큰, 아니면 beltian 토큰을 쓴다.

## 5. 문서

README(ko/en) 좌표 전부 교체 + "2.x에서 옮겨오기" 절(앵커 `migrating-from-2x`, relocation 메시지가 이 링크를 가리킴),
PUBLISHING.md(두 계정·secret·순서), RELEASING.md(체크리스트). 날짜가 박힌 과거 설계·피드백 문서는 기록이므로 두지 않는다.

## 6. 범위 밖

- Java 패키지 이름 변경(`io.pjacoco` → `dev.testseam...`): 소스 호환이 깨져 이득이 없다.
- 옛 plugin id의 Portal deprecation 요청: 3.0.0이 공개된 뒤 별도로.
- 태그·Central·Plugin Portal 배포·GitHub Release 발행: 되돌릴 수 없으므로 Baek 승인 뒤 별도 실행.
