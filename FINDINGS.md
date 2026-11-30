# 테스트 보강 결과 (브랜치 `test/coverage-and-ci`)

> pstack `poteto-mode` 스킬은 모델이 호출할 수 없게 막혀 있어 일반 방식으로 진행했다.

## 테스트 수 (`mvn clean verify`, 로컬 JDK 21 / CI JDK 17)

| 모듈 | 기준선 | 최종 | skipped | failures | errors |
|---|---|---|---|---|---|
| sync-monitor | 4 | 94 | 0 | 0 | 0 |
| shift-helper | 5 | 60 | 0 | 0 | 0 |
| **합계** | **9** | **154** | **0** | **0** | **0** |

기준선은 전부 통과 상태였다.

## 추가한 테스트

**sync-monitor**
- `BookingImportServiceTest`: 신규 import 필드 매핑, 채널별 동일 외부 ID 분리, 상태 변경 → updated + `UPDATED` 로그, PENDING→IMPORTED 동기화 감지, 결과 메시지, 빈 피드
- `MockBookingReservationConnectorTest`: 데모 시나리오 불변식(8건, 키 유일, 날짜·지연 유효, PENDING 1건)
- `ReservationServiceTest`, `SyncLogServiceTest`: 조회/404, acknowledge 시 채널 호출·상태·로그
- `RoomAssignmentServiceTest`: 연박(back-to-back) 허용, 타입/비활성/정원 필터, 취소 배정 비차단, 400/404/409 경로, 배정 로그, 배정 객실 맵
- `AutoAssignmentServiceTest`: 빈 방 NEW, 재배치(MOVED) 후 객실별 비중첩, preview 무저장, commit 저장·로그, 체크인 손님 LOCKED, 불가 시 409·무변경, 퇴실 배정 무시, 타 객실 타입 격리, ACKNOWLEDGED 허용, PENDING/중복 배정/404 거부
- `DashboardServiceTest`: 0 상태, 오버부킹 위험(빈 방 없음/비활성·소형 방/타입 없음/취소 제외), 평균 지연(누락·음수 제외, 소수점), PENDING만 미반영 집계
- `ReservationControllerTest`, `DashboardAndImportControllerTest`(`@WebMvcTest`): JSON 형태, 상태코드 매핑, `ApiExceptionHandler` 에러 바디, CORS(localhost 허용/외부 거부)
- `DataInitializerTest`: 10개 시드, 재실행 멱등
- `SyncMonitorFlowIntegrationTest`(`@SpringBootTest`): import 멱등 → 후보 조회 → 배정 → 대시보드 반영, PENDING 배정 거부, 404

**shift-helper**
- `DomainModelTest`: Reservation/Room/Assignment 검증·동작, `AssignmentPlan.infeasible`
- `AssignmentPlannerTest`(+8): 연박 재사용, LOCKED 보고, 오늘 체크인 = LOCKED, 정원·비중첩 불변식, 불가 메시지
- `AssignmentApplicationServiceTest`, `MasterDataApplicationServiceTest`: in-memory 포트 + 고정 Clock으로 preview/commit/재배치/404/409/사용불가 객실 제외
- `PersistenceAdapterTest`(`@DataJpaTest`): 어댑터 왕복, in-service 필터, `findActiveOn` 경계(퇴실일 = 기준일 제외), move 시 같은 행 갱신, 객실 번호 유일 제약
- `ShiftHelperApiIntegrationTest`(`@SpringBootTest`): REST 전 구간(등록/토글/예약/preview/commit/재배치/400/404/409). 이 모듈엔 컨텍스트 로드 테스트도 없었다.

## CI
`.github/workflows/ci.yml`: push(main)·PR에서 JDK 17(temurin) + `mvn -B clean verify`, surefire 리포트 업로드. 프론트엔드는 범위 밖.

## 발견한 버그 (8건, 모두 수정)

테스트 보강 중 `@Disabled` 재현 테스트로 기록했던 8건을 후속 요청으로 모두 고쳤다. 재현 테스트는 전부 다시 활성화했고 통과한다(활성화 전 실패 확인함).

| # | 모듈 | 버그 | 수정 | 테스트 |
|---|---|---|---|---|
| 1 | sync-monitor | 재-import가 로컬 `ACKNOWLEDGED`를 채널 값 `IMPORTED_TO_PMS`로 되돌리고 `updated`로 집계 | `BookingImportService`: `ACKNOWLEDGED`→`IMPORTED_TO_PMS` 전이만 무시. 채널의 `FAILED` 등 다른 값은 그대로 반영 | `BookingImportServiceTest#reimportDoesNotRevertLocalAcknowledgement`, `#channelFailureStillOverridesLocalAcknowledgement`(신규) |
| 2 | sync-monitor | 수동 배정은 `IMPORTED_TO_PMS`만 허용(자동 배정은 `ACKNOWLEDGED`도 허용) → acknowledge 후 수동 배정 불가 | `RoomAssignmentService`: 자동 배정과 같은 규칙(`IMPORTED_TO_PMS`·`ACKNOWLEDGED`) | `RoomAssignmentServiceTest#acknowledgedReservationCanBeAssignedManually` |
| 3 | sync-monitor | 재배치 시 후보 객실을 대상 예약 인원으로만 걸러, 옮겨지는 4인 예약이 2인실로 MOVED | `AutoAssignmentService`: 배치 루프에서 예약별 정원 검사 | `AutoAssignmentServiceTest#reshuffleNeverPlacesAPartyInARoomBelowItsSize` |
| 4 | sync-monitor | 대시보드 미배정·오버부킹 위험 집계가 `CONFIRMED`만 봄 → `MODIFIED` 누락 | `DashboardService`: `CANCELLED`가 아닌 예약 집계(`findByReservationStatusNot`) | `DashboardServiceTest#modifiedReservationStillCountsAsUnassignedAndRisk` |
| 5 | sync-monitor | 채널 취소 후에도 배정이 `ASSIGNED`로 남아 객실 점유 | `BookingImportService`: 취소 전이 시 배정 해제 + `ASSIGNMENT_RELEASED` 로그. `RoomAssignmentRepository` 점유 쿼리 3개가 취소 예약 무시 | `RoomAssignmentServiceTest#cancelledReservationNoLongerBlocksItsRoom`, `BookingImportServiceTest#channelCancellationReleasesTheRoomAssignment`(신규) |
| 6 | shift-helper | 사용불가 객실에서 옮겨지는 예약의 `previousRoomNumber`가 null(planner가 in-service 객실만 받음) | `AssignmentPlanner`가 전체 객실을 받아 in-service만 배치에 쓰고 나머지는 조회용. `AssignmentApplicationService`는 `findAll()` 전달 | `AssignmentPlannerTest#moved_out_of_an_out_of_service_room_reports_previous_room_number`, `AssignmentApplicationServiceTest#guestInARoomTakenOutOfServiceIsMovedWithPreviousRoomNumber`(신규) |
| 7 | 양쪽 | 재배치 planner가 사전도착 배정을 처음부터 다시 놓아 불필요한 MOVED 발생 | 두 planner: 이동 수가 적은 조합부터(0명, 1명, 2명, 3명) 나머지를 유지한 채 배치해 보고, 처음 성공한 크기에서 실제 이동이 가장 적은 안을 고른다. 한도(선택 이동 3명, 평가 20,000회)를 넘으면 기존 greedy 재배치 | `AssignmentPlannerTest#pre_arrival_guest_keeps_its_room_when_no_move_is_needed`, `AutoAssignmentServiceTest#preArrivalAssignmentKeepsItsRoomWhenNoMoveIsNeeded`, 이동 최소화: `AssignmentPlannerTest#reshuffle_moves_only_as_many_guests_as_needed`, `#large_party_displaces_exactly_one_small_party_into_the_small_room`, `AutoAssignmentServiceTest#reshuffleMovesOnlyAsManyGuestsAsNeeded`(신규) |
| 8 | shift-helper | 중복 객실 번호 등록 시 500 | `MasterDataApplicationService`: 사전 중복 확인 → 409. `RestExceptionHandler`: `DataIntegrityViolationException` → 409(동시 등록 대비) | `ShiftHelperApiIntegrationTest#duplicateRoomNumberIsClientError`, `MasterDataApplicationServiceTest#duplicateRoomNumberIsRejectedWithConflict`(신규) |

## 사람이 확인할 항목 (수정하면서 정한 규칙)
- #1: `pmsSyncStatus`는 채널 값을 따르되, 로컬 `ACKNOWLEDGED`는 채널 `IMPORTED_TO_PMS`로 되돌리지 않는다. 채널이 `FAILED`/`PENDING_IMPORT`를 보내면 그 값이 이긴다.
- #5: 해제 시점은 import. 취소가 다시 `CONFIRMED`로 바뀌어도 배정은 자동 복구되지 않는다(재배정 필요).
- #7: 재배치가 필요하면 이동 인원을 최소화한다. 단, 선택 이동 3명까지만 전수 탐색하고 그 이상은 greedy로 넘어간다(이동 최소 보장 없음, 배정 가능 여부는 기존과 같음). 사용불가·정원 부족 객실의 손님은 항상 이동 대상이다. 각 조합 안의 배치는 greedy라 이론상 놓치는 해가 있을 수 있다. sync-monitor와 shift-helper에 같은 알고리즘이 중복돼 있다.
- #8: 사전 확인은 `findAll()` 순회다(호텔 규모라 충분). 포트에 `existsByNumber`를 두는 편이 깔끔할 수 있다.
- `AutoAssignmentService`는 이제 `Clock`을 주입받는다(`config/ClockConfig`). 테스트는 고정 시계로 "오늘"을 2026-06-02에 고정한다(shift-helper와 같은 방식).
- shift-helper `application.properties`의 `jdbc:h2:mem:shift;DB_CLOSE_DELAY=-1` + `ddl-auto=update`는 같은 JVM의 컨텍스트 간 데이터가 남는다. 통합 테스트는 `@Transactional` 롤백으로 격리했다.
- 로컬은 JDK 21에서 검증. JDK 17은 CI에서 확인.

## 못 한 것
- 프론트엔드(`frontend-shift`, `sync-monitor/frontend`) 테스트·CI — 범위 밖.
- 커버리지 리포트(JaCoCo) — 새 의존성 추가를 피했다.
