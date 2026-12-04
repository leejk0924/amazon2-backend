# 0006. 수집 상태는 batch_execution에서 계산한다

- Issue: #65
- PR: #96
- Related: #64 (PR #83 주차별 수집 시간 조회), #58 (PR #59 스케줄러 타임존), ADR 0002, ADR 0005 (실행 상태 기록)
- 상태: 채택

## 맥락

관리자는 주간 포스팅 현황 페이지에서 크롤링이 제대로 돌고 있는지 알 수 없다. 이슈 #65는 상단 카드를 수집 상태 표시로 바꾸자고 한다. 카드에는 상태 색, 마지막 수집 시각, 이번 주 수집 건수가 들어간다.

이슈 본문은 새 `CrawlLog` 테이블과 `PostingScheduler`의 로그 저장을 제안한다. 그런데 `batch_execution` 테이블이 이미 실행마다 시작/종료 시각, 상태, 건수를 저장한다. #64(PR #83)의 수집 시간 조회와 #80~#90의 실행 상태 기록도 이 테이블을 쓴다.

정기 배치는 매주 월요일 00:00(Asia/Seoul)에 한 번 돈다. 이슈 예시의 24시간 기준을 쓰면 대부분의 시간 동안 노랑이 된다.

이 PR은 백엔드만 다룬다. 프론트엔드 상단 카드 교체는 이 저장소 밖이다.

## 결정

1. 새 테이블을 만들지 않는다. `batch_execution`을 수집 이력으로 쓴다. `PostingScheduler`에 로그 저장을 더하지 않는다.
2. `GET /api/postings/crawl/status`를 기존 `MonitoringController`/`MonitoringService`에 붙인다. Swagger 설명은 `MonitoringApiSpec`에 둔다. 응답은 `CrawlStatusResponse(status, lastCollectedAt, weeklyPostingCount)`다.
3. 판정 대상은 `IN_PROGRESS`가 아닌 실행 가운데 `started_at`이 가장 늦은 한 건이다(`findLatestFinishedExecution`). 진행 중인 최근 실행은 건너뛰고 그 이전 실행으로 판단한다.
4. 상태 기준은 다음과 같다.
   - RED: 판정 대상이 `FAILED`다.
   - YELLOW: 판정 대상이 없거나, `COMPLETED`인데 종료 시각이 지금보다 8일(주기 7일 + 하루 여유) 넘게 이르다.
   - GREEN: 그 밖. 종료 시각이 정확히 8일 전이면 GREEN이다.
   - 기준 기간 8일은 `MonitoringService`의 상수다. 설정 프로퍼티로 두지 않는다.
5. `lastCollectedAt`은 판정 대상의 `completed_at`이다. 실패한 실행이면 실패로 끝난 시각이다. 판정 대상이 없으면 `null`이다.
6. `weeklyPostingCount`는 "이번 주에 수집된" 포스팅 수다. Asia/Seoul 기준 이번 주 월요일에서 한 주를 뺀 날짜를 `week_start_date`로 가진 `posting` 행의 요일별 수(`null`은 0)를 모두 더한다. 이번 주 월요일 정기 배치가 수집하는 주가 이 주다. 회원 탈퇴 여부로 거르지 않는다. 기존 주간 통계(`getWeeklyStatistics`)의 총 포스팅 수와 같은 기준이다.
7. 시간은 주입한 `Clock`으로 읽는다. 기존에 `Clock` 빈이 없어서 `ClockConfig`에 `Clock.systemDefaultZone()` 빈을 하나 둔다. 8일 비교는 이 시계의 지역 시각으로 한다. 주 경계는 같은 시계를 Asia/Seoul로 바꿔 계산한다.

## 근거

- 같은 사실을 두 번 저장하지 않는다. 실행 결과는 이미 `batch_execution`에 있다. 로그 테이블을 더하면 두 기록이 어긋날 수 있고 마이그레이션도 늘어난다.
- `FAILED`가 아닌 끝난 실행은 `COMPLETED`뿐이다. 그래서 "가장 최근 끝난 실행"과 "마지막 `COMPLETED`" 판정을 한 행 조회로 할 수 있다. 최근 실행이 `COMPLETED`면 그 행이 곧 마지막 `COMPLETED`다.
- `completed_at`은 `BatchExecution.complete()/fail()`이 JVM 기본 시간대의 `LocalDateTime.now()`로 쓴다. 비교하는 쪽도 같은 시간대여야 한다. 그래서 `Clock` 빈은 시스템 기본 시간대다.
- 주 경계는 업무 기준 시간대를 따라야 한다. #58은 정기 배치 cron을 Asia/Seoul로 고정했다. 운영 컨테이너 JVM은 UTC다(PR #59 본문). UTC로 주를 자르면 한국 시간 월요일 00:00~08:59에 전 주를 가리킨다.
- 이번 주 `week_start_date`를 그대로 세면 정기 배치 흐름에서는 늘 0이다. 이번 주 데이터는 다음 주 월요일에야 수집되기 때문이다.

## 기각한 대안

- **새 `CrawlLog` 테이블과 스케줄러 로그 저장.** `batch_execution`과 같은 정보를 다시 저장한다. 마이그레이션이 늘고 두 기록을 맞춰야 한다.
- **이슈 예시의 24시간 기준.** 배치가 주 1회라 대부분의 시간 동안 노랑이다. 상태 표시가 의미를 잃는다.
- **기준 기간을 설정 프로퍼티로 두기.** 지금 바꿀 필요가 없다. 필요해지면 그때 바꾼다.
- **이번 주 월요일을 `week_start_date`로 세기.** 정기 배치 흐름에서는 늘 0이다.
- **마지막 `COMPLETED` 실행의 `start_date` 주를 세기.** 수집이 몇 주 멈춰도 오래된 주의 건수를 "이번 주"로 보여 준다. 상태 색과 건수가 서로 다른 시점을 말하게 된다.
- **`StatisticsService.getWeeklyStatistics()` 재사용.** 같은 숫자를 얻지만 서비스 사이 의존이 생기고 회원 수 조회가 덧붙는다. 합계 쿼리 하나가 더 작다.
- **`Clock` 빈을 Asia/Seoul로 두기.** `completed_at`은 JVM 기본 시간대로 저장된다. 운영(UTC)에서 8일 비교가 9시간 어긋난다.

## 결과와 한계

- 테스트: `MonitoringServiceTest`가 `Clock.fixed(..., UTC)`로 운영 컨테이너 시간대를 흉내 내고 GREEN(정확히 8일), YELLOW(8일 1초 전 완료, 끝난 실행 없음), RED, 주 경계(한국 시간 일요일 23:59:59와 월요일 00:00)를 본다. `BatchExecutionRepositoryTest`(Testcontainers MySQL)가 진행 중 실행 건너뛰기를, `PostingRepositoryTest`가 요일별 합계와 다른 주 제외를 본다. `MonitoringControllerTest`가 200 응답을 본다. 시간대를 UTC로 바꾸기, `IN_PROGRESS` 조건 빼기, 비교 방향 뒤집기, 요일 하나 빼기를 각각 넣었을 때 해당 테스트가 실패하는 것을 확인했다.
- 프론트엔드 카드 교체는 포함하지 않는다. 별도 저장소에서 이 API를 써서 바꿔야 한다.
- 기준 기간 8일과 Asia/Seoul은 코드 상수다. 배치 주기를 바꾸면 함께 바꿔야 한다.
- `lastCollectedAt`은 시간대 정보 없는 `LocalDateTime`이다. 값은 JVM 기본 시간대(운영은 UTC) 기준이다. 기존 수집 시간 조회 API(#64)와 같은 방식이다. 프론트엔드가 이를 한국 시간으로 읽으면 "n시간 전" 표시가 9시간 어긋난다.
- 수동 배치(`MANUAL`)도 판정 대상이다. 지난 주를 다시 수집한 수동 실행이 성공하면 정기 배치가 실패했더라도 GREEN이 될 수 있다.
- 비정상 종료로 `IN_PROGRESS`에 멈춘 행은 계속 건너뛴다. 그 뒤로 실행이 없으면 직전 결과가 유지되고, 8일이 지나면 YELLOW가 된다.
- `PostingScheduler`는 수집 주를 JVM 기본 시간대의 `LocalDate.now()`로 계산한다. 운영 JVM이 UTC라면 한국 시간 월요일 00:00은 UTC 일요일이라, 정기 배치가 지난주가 아니라 2주 전 주를 수집한다(코드 추론, 운영 시간대는 PR #59 본문 기준). 이 경우 `weeklyPostingCount`는 정기 배치가 수집하지 않은 주를 세어 0이 된다. 이 이슈의 범위 밖이라 고치지 않는다.
