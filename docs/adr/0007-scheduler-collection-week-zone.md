# 0007. 정기 배치 수집 주는 Asia/Seoul 날짜로 계산한다

- Issue: #97
- PR: #TBD
- Related: #58 (PR #59 스케줄러 타임존), #65 (PR #96 수집 상태 조회, ADR 0006)
- 상태: 채택

## 맥락

`PostingScheduler.scheduleWeeklyBatch()`는 cron `0 0 0 ? * MON`, `zone = "Asia/Seoul"`로 한국 시간 월요일 00:00에 돈다(#58, PR #59). 그런데 수집할 주는 `LocalDate.now()`로 계산했다. 이 값은 JVM 기본 시간대의 날짜다.

JVM이 UTC라면 한국 시간 월요일 00:00은 UTC 일요일 15:00이다. 오늘이 일요일이니 "이번 주 월요일"이 한 주 앞당겨지고, 정기 배치는 직전 주가 아니라 2주 전 주를 수집한다. #65(ADR 0006)의 이번 주 수집 건수는 정기 배치가 수집하지 않은 주를 세게 되어 0이 된다.

운영 JVM이 UTC라는 근거는 PR #59 본문뿐이다. 직접 확인하지 않았다(추론, 확인 안 됨).

## 결정

1. 수집 주 계산의 기준 날짜를 `LocalDate.now(clock.withZone(ZoneId.of(CollectionZone.NAME)))`로 읽는다. 시계는 PR #96에서 추가한 `Clock` 빈을 생성자로 주입한다.
2. 수집 시간대 `"Asia/Seoul"`은 `posting.config.CollectionZone.NAME` 한 곳에 둔다. `@Scheduled`의 `zone`, 스케줄러의 수집 주 계산, `MonitoringService`의 주 경계가 모두 이 상수를 쓴다.
3. 상수는 `String`이다. 애노테이션 속성에는 컴파일 시점 상수만 넣을 수 있어서 `ZoneId`로는 cron과 값을 공유할 수 없다. `ZoneId`가 필요한 곳은 `ZoneId.of(CollectionZone.NAME)`로 만든다.
4. 지난 주 월요일을 구하는 `getLastMonday` 로직은 그대로 둔다. 잘못된 것은 입력 날짜였고, 계산은 맞다.

## 근거

- 결함의 첫 지점은 "오늘"을 어느 시간대 날짜로 보느냐다. cron이 Asia/Seoul로 깨우니 같은 시간대로 날짜를 읽어야 한다. 이렇게 하면 JVM 시간대가 UTC든 KST든 같은 주가 나온다.
- 시간대를 한 상수에 두면 cron과 날짜 계산이 따로 바뀌어 다시 어긋날 수 없다. 기존 `MonitoringService.COLLECTION_ZONE`은 `private ZoneId`라 애노테이션에서 쓸 수 없었다. 그래서 `String` 상수를 새로 두고 `MonitoringService`도 그 값을 읽게 했다.
- `Clock`을 주입하면 테스트가 JVM 시간대를 바꾸지 않고 UTC 시계로 운영 상황을 재현할 수 있다. 로컬 JVM은 KST라 `LocalDate.now()`로는 결함이 드러나지 않는다.

## 기각한 대안

- **JVM 기본 시간대를 Asia/Seoul로 강제(`-Duser.timezone`, `TimeZone.setDefault`).** 배포 설정에 기대게 된다. 또 `BatchExecution.completedAt` 같은 `LocalDateTime.now()` 저장값의 의미까지 바뀌어, 기존 행과 새 행의 시간대가 섞인다.
- **cron을 UTC로 바꾸기.** #58의 결정(한국 시간 월요일 자정 실행)을 뒤집는다. 날짜 계산은 여전히 JVM 시간대에 기대므로 결함도 남는다.
- **`ZoneId` 상수를 따로 하나 더 두기.** 같은 시간대를 두 번 적게 되어 이 이슈가 막으려는 중복이 다시 생긴다.

## 결과와 한계

- 테스트: `PostingSchedulerTest`가 `Clock.fixed(2026-11-29T15:00:00Z, UTC)`(한국 시간 2026-11-30 월요일 00:00)로 정기 배치를 돌리고, `executeBatch(2026-11-23, 2026-11-29, "SCHEDULED")` 호출을 확인한다. 수정 전 커밋(4bd03d3, 시계만 주입하고 시계의 시간대로 날짜를 읽음)에서는 `executeBatch(2026-11-16, 2026-11-22, "SCHEDULED")`가 호출되어 실패했다.
- 운영 JVM이 실제로 UTC인지는 확인하지 않았다(추론, 확인 안 됨). 이 수정은 JVM 시간대와 상관없이 맞는 주를 내므로 어느 쪽이든 안전하다.
- 이미 2주 전 주로 수집된 과거 정기 배치 결과는 고치지 않는다. 빠진 주가 있다면 수동 배치로 다시 수집해야 한다.
- `BatchExecution.completedAt` 등 `LocalDateTime` 저장값은 여전히 JVM 기본 시간대다. 이 결정은 그 값을 바꾸지 않는다(ADR 0006의 한계와 같다).
