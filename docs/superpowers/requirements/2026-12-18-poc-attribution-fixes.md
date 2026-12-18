# PoC 귀속 측정 후속 수정 (포크 이슈 #1–#5)

Agentic BBTG phase-0 PoC 항목 4(per-test 커버리지 귀속 측정)에서 나온 포크 이슈 5개를 고친다.
v2.1.0(REQ-MM, PR #38) 위에 얹는 다음 사이클이며, REQ-MM-015의 "신규 옵션 0 / 핫패스 무변경" 고정은
이번 사이클에서 의도적으로 갱신한다(아래 "표면 변경").

| 이슈 | 문제 | 수정 | 검증 |
|---|---|---|---|
| #1 | reaper가 evict한 trace 키가 다시 오면 `<key>.exec`를 덮어써 앞 generation 커버리지 손실 | evict/stop된 키의 이력(JVM 안 LRU 100,000)을 남겨 같은 키로 다시 생긴 store는 generation+1로 이어받고, ExecWriter가 기존 exec와 probe OR 병합. 제어 평면 `start`(재시도)는 기존대로 새 실행=덮어쓰기. exec/사이드카 쓰기는 임시 파일 → 원자적 이동 | `KeyContinuationTest` (병합 비활성화 시 실패 확인) |
| #2 | 귀속 안 된 probe는 카운터만 있고 어떤 코드인지 알 수 없음 | `unattributedExec=true`(기본 false)면 `DropAttributor`가 `_startup / _unattributed / _ambiguous / _single-active` 진단 store에 기록, 종료 훅에서 exec로 작성. 진단 store는 레지스트리 밖이라 active 판정에 영향 없음. `TraceCoverageMerger`는 진단 exec를 unmapped로 세지 않음 | `DropAttributorCaptureTest`, `TraceCoverageMergerTest`, `PocAttributionForkedE2E` |
| #3 | Spring CGLIB·Hibernate 프록시 classId가 리포트에서 매칭 불가 | `excludeGenerated=true`(기본) 시 생성 프록시 패턴을 사용자 `excludes`와 합쳐 제외 | `GeneratedClassExclusionTest` |
| #4 | trace exec를 테스트 타임라인에 놓을 정보 부족 | 사이드카에 `flushCount, generation, keySource, firstProbeAtMillis, lastProbeAtMillis` | `KeyContinuationTest` |
| #5 | 비동기·메시징 경로에서 testId 대신 traceId로만 귀속 | `testKeyHeader=<이름>`: HTTP 헤더 + JMS/Spring JMS/Spring Kafka(레코드)/Spring AMQP 리스너의 메시지 헤더 값을 testId로 사용, 리스너 호출 동안 컨텍스트 고정 후 복원. 키는 REQ-MM-006과 같이 일반 레지스트리 규칙(strict/lenient)을 따름 | `TestKeyHeaderTest`, `MessagingAdviceTest`, `MessagingWeaveIT`(실제 라이브러리 타입), `PocAttributionForkedE2E`(실 에이전트 jar, 헤더 옵션 제거 시 실패 확인) |

## 표면 변경 (REQ-MM-015 갱신)

- `AgentOptions.KNOWN_KEYS` 23 → 26: `unattributedExec`, `excludeGenerated`, `testKeyHeader`.
  `AgentOptionsParseWarningsTest#knownKeysSetIsFrozenForThisCycle`를 26으로 다시 고정.
- 핫패스: `recordCoverage`의 `store == null` 분기만 `a.attribute(clazz, classId, probeId)`로 바뀜(probe 식별자 전달).
  귀속 성공 경로는 무변경. `HotPathGuardTest` 해시 재고정, `HotPathInvariantTest` 통과.
- Java 8 호환 유지(agent source/target 1.8).

## 알려진 한계

- #1 이력은 JVM 메모리에만 있음: 에이전트 재시작 후 같은 키가 오면 덮어씀.
- #4 `lastProbeAtMillis`는 reaper tick/flush 시점 해상도(최선 노력). `firstProbeAtMillis`는 첫 신규 클래스 기록 시각.
- #5 Kafka 배치 리스너, `@KafkaListener`가 아닌 순수 `KafkaConsumer.poll` 루프, 리액티브 컨슈머는 대상 아님.
  헤더 키는 strict 레지스트리에서 `start`된 testId만 받음(`autoRegister=true`로 완화).
