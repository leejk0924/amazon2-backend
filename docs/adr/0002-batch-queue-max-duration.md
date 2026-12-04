# 0002. 배치 큐 처리에 전체 실행 시간 상한을 둔다

- Issue: #80
- PR: #88
- Related: #77 (재시도 카운트 미증가로 인한 재시도 무한 반복)
- 상태: 채택

## 맥락

`BatchService.executeBatch()`는 큐를 단일 작업 스레드에서 소비하고, 같은 스레드가 재시도할 작업을 같은 큐에 다시 넣는다. 호출 스레드는 `future.get()`으로 끝날 때까지 기다린다. 재시도 정책에 결함이 생기면(#77처럼 재시도 횟수가 오르지 않으면) 큐가 비지 않는다. 그러면 작업 스레드는 멈추지 않고, 호출 스레드도 돌아오지 않으며, `batch_execution` 행은 계속 `IN_PROGRESS`로 남는다.

`processQueue()`에는 `task == null`일 때 100ms 자는 분기가 있었다. 큐를 소비하는 스레드가 하나뿐이라 `poll()`이 `null`이면 큐는 비어 있고 루프 조건이 거짓이 된다. 이 분기에는 도달할 수 없다.

## 결정

1. `future.get()`을 `future.get(batch.max-duration)`으로 바꾼다. 시간을 넘기면 실행별 취소 플래그(`AtomicBoolean`)를 세우고 `executor.shutdownNow()`로 작업 스레드를 interrupt한다. 그다음 작업 스레드가 멈출 때까지 최대 30초 기다린 뒤 실행을 `FAILED`로 기록한다. 이때 상한, 처리 건수, 재시도 건수, 실패 건수를 에러 로그로 남긴다. 이 30초 종료 유예 중에 호출 스레드가 interrupt되어도 유예를 끝내지 않는다. 남은 유예 시간 안에서 작업 스레드 종료를 계속 기다리고, `FAILED`를 저장한 뒤 호출 스레드의 interrupt 상태를 되돌린다.
2. 작업 루프는 두 곳에서 취소 플래그와 interrupt 플래그를 확인하고, 둘 중 하나라도 서 있으면 남은 작업을 버리고 끝난다. 큐에서 작업을 꺼내기 전에 한 번, `rateLimiter.acquire()`에서 돌아온 직후 처리기를 부르기 전에 한 번 확인한다.
3. 상한은 `batch.max-duration` 프로퍼티(`Duration`)로 둔다. `BatchProperties` 레코드(`@ConfigurationProperties(prefix = "batch")`)가 바인딩하고, 기본값은 `@DefaultValue("PT2H")`, 즉 2시간이다. 날짜 범위에 비례해 늘리지 않는다. 더 긴 실행이 필요하면 운영자가 프로퍼티를 올린다. 레코드의 compact constructor가 바인딩 시점에 값이 0보다 크고 `Duration.ofMillis(Long.MAX_VALUE)` 이하인지 확인한다. 아니면 `IllegalArgumentException`을 던지고, 애플리케이션 시작이 실패한다.
4. 도달할 수 없는 `task == null` sleep 분기를 지운다.
5. `finally`의 `executor.shutdown()`을 `shutdownNow()`로 바꾸고, 그 전에 취소 플래그도 세운다. 정상 종료 경로에서는 작업 스레드가 이미 끝나 있어 차이가 없다. 호출 스레드가 interrupt된 경로에서는 작업 스레드도 함께 멈춘다.
6. 정기 배치 스케줄러(`PostingScheduler`)는 `executeBatch()`가 돌려준 실행 id로 `batch_execution`의 최종 상태를 읽는다. `COMPLETED`일 때만 성공 로그를 남기고, 그 밖의 상태는 실행 id와 상태를 담은 에러 로그로 남긴다.

### 기본값 계산 (질문 80-1, 메인 에이전트 답)

작업 구현자는 회원 수가 코드에 없어 기본값을 정할 수 없다고 질문했다(`q-80-1`). 메인 에이전트의 답은 다음과 같다.

코드에서 나오는 값:

| 항목 | 값 | 출처 |
|---|---|---|
| 요청 간격 | 2초 | `BatchConfiguration.rateLimiter()`의 `new RateLimiter(2000)` |
| 작업 1건 최대 시도 | 3회 | `ErrorHandler.MAX_RETRY_COUNT = 3` |
| 정기 배치 범위 | 7일 | `PostingScheduler`(지난주 월~일) |

회원 수(N)는 저장소에 없다. #73 이슈 본문의 알림 예시 "30명 중 28명 성공"을 운영 규모 추정치로 쓴다. 이 값은 검증되지 않았다.

계산식은 "작업 수 × 최대 시도 × 요청 간격"이고, 모든 작업이 재시도 한도까지 실패한다고 가정한다. 아래 값은 요청 간격(2초) 기준 추정치이며 최악 실행 시간이 아니다. `RateLimiter`는 요청 시작 간격의 최솟값만 정한다. 요청 한 건이 느리면(스크래퍼 최대 connect 10초 + 응답 10초) 그만큼 더 걸리고, 결과 저장 시간도 더해질 수 있다.

- 7일 정기 배치: 30 × 7 × 3 × 2초 = 1,260초(약 21분)
- 30일 수동 백필: 30 × 30 × 3 × 2초 = 5,400초(90분)

둘 다 2시간 안에 든다. 그래서 기본값을 `PT2H`로 정했다.

## 근거

- 반복 횟수와 무관하게 "언젠가는 끝난다"를 시간으로 보장한다. 재시도 정책 결함(#77 같은)이 다시 생겨도 배치는 `FAILED`로 끝나고 로그로 드러난다. 상한이 걸리는 구간은 작업 스레드의 큐 처리 완료를 기다리는 `future.get()` 한 곳이다. `executeBatch()` 호출 하나는 아래 순서로 흐르고, 3단계 말고는 시간 상한이 없다.
  1. 실행 행 저장(`createExecution()`). DB 저장 시간만큼 걸린다.
  2. 회원 조회와 큐 준비(`memberRepository.findAll()`, `prepareQueue()`). 작업 수가 큐 용량(1,000)을 넘으면 작업 스레드를 띄우기 전에 `put()`에서 멈춘다(https://github.com/leejk0924/amazon2-backend/issues/89).
  3. 작업 완료 대기. 최대 `batch.max-duration`.
  4. 상한에 닿았을 때만 종료 유예. 작업 스레드가 멈추기를 최대 30초 기다린다. 작업 스레드가 먼저 멈추면 그 즉시 끝난다.
  5. 최종 상태 저장(`completeExecution()` 또는 `failExecution()`). DB 저장 시간만큼 걸린다.

  그래서 상한에 걸린 호출은 1, 2단계 시간 + `batch.max-duration` + 최대 30초 + `FAILED` 저장 시간 뒤에 돌아온다. `batch.max-duration` + 30초는 3, 4단계만 묶는 상한이다.
- 상한을 넘었을 때 interrupt만 보내고 바로 `FAILED`를 쓰면, 아직 돌고 있는 작업 스레드가 같은 `BatchExecution` 객체를 다시 저장할 수 있다. 작업 스레드가 멈춘 뒤에 `FAILED`를 기록하면 이 경합이 없다. 대기 상한 30초는 스크래퍼 요청 한 건의 최대 시간(connect 10초 + 응답 10초)보다 길다.
- 종료 유예 중 호출 스레드가 interrupt되어도 유예를 끊지 않는다. 끊고 바로 `FAILED`를 저장하면 아직 도는 작업 스레드의 늦은 커밋(`BatchTaskProcessor`의 카운터 저장)이 `FAILED`를 이전 상태로 덮어쓸 수 있다. 이 경합은 아래 "결과와 한계"에서 30초 유예를 다 쓰고도 작업 스레드가 멈추지 않은 경우에만 받아들였다. 호출 스레드 interrupt로 유예를 끊으면 그 구간이 앞당겨 열린다. 유예는 최대 30초라 호출 반환이 그 이상 늦어지지 않는다. interrupt 신호는 버리지 않는다. `FAILED`를 저장한 뒤 되돌려서 호출한 쪽이 볼 수 있게 한다.
- `batch.max-duration` 검증은 설정을 읽는 경계인 바인딩 시점에 둔다. 0 이하 값이면 `future.get()`이 바로 시간 초과로 끝나 모든 배치가 `FAILED`가 된다. `Duration.ofMillis(Long.MAX_VALUE)`보다 큰 값이면 `toMillis()`가 `ArithmeticException`을 던진다. 이 예외는 실행 행을 저장한 뒤에 나므로 그 행이 `IN_PROGRESS`로 남는다. 잘못된 값은 배치를 돌릴 때가 아니라 애플리케이션을 시작할 때 드러나야 한다. 막는 범위는 0 이하 값과 밀리초로 표현할 수 없는 값뿐이다.
- interrupt 플래그만 보면 작업 처리기가 interrupt를 삼켰을 때(예외를 잡고 플래그를 다시 세우지 않을 때) 루프가 멈추지 않는다. 실행별 취소 플래그는 처리기가 지울 수 없으므로, 처리기의 interrupt 처리 방식과 무관하게 다음 작업 전에 멈춘다. 지금의 `BatchTaskProcessor.requeue()`와 `NaverBlogScraper`는 interrupt를 잡은 뒤 플래그를 다시 세우지만, 루프의 정지가 이 전제에 기대지 않게 했다.
- 작업을 꺼낸 뒤 `rateLimiter.acquire()`에서 기다리는 동안 상한에 닿을 수 있다. `acquire()`는 `synchronized`라 모니터 진입 대기는 interrupt로 풀리지 않고, 진입 뒤 기다릴 시간이 0 이하면 `sleep`도 건너뛴다. 그래서 `acquire()`에서 돌아온 직후 다시 확인해, 상한 뒤에는 이미 꺼낸 작업도 처리기에 넘기지 않는다.
- 단위 테스트(`BatchServiceTest.executeBatch_failsAndStopsWorkerWhenMaxDurationExceeded`)는 처리할 때마다 같은 작업을 다시 넣는 처리기로 끝나지 않는 재시도를 만들고, 상한을 300ms로 둔다. 수정 전에는 `@Timeout(10)`에 걸려 실패했다. 수정 후에는 배치가 상한 안에 `FAILED`로 끝나고, 작업 스레드가 종료되며, 이후 처리 횟수가 늘지 않는다. 루프의 interrupt 확인만 빼면 같은 테스트가 다시 실패한다(변이 확인).
- `BatchServiceTest.executeBatch_stopsWhenProcessorSwallowsInterrupt`는 `InterruptedException`을 잡고 버린 뒤 재큐잉하는 처리기를 쓴다. 취소 플래그 도입 전에는 루프가 멈추지 않아 `@Timeout(10)`에 걸렸다. `BatchServiceTest.executeBatch_doesNotStartPolledTaskAfterMaxDuration`은 취소 신호(작업 스레드 interrupt)를 받을 때까지 돌아오지 않고, 받으면 interrupt 상태를 남긴 채 정상 반환하는 `RateLimiter`를 쓴다. `synchronized` 모니터 진입 대기가 상한 뒤에 풀리는 경우와 같은 흐름이다. 고정 sleep 없이 "상한 뒤에 `acquire()`가 반환하는" 순서를 늘 만든다. 도입 전에는 상한 뒤 처리기가 1회 호출됐고, 지금은 0회다. `acquire()` 직후 확인만 빼면 이 테스트가 다시 실패한다(변이 확인).
- `BatchServiceTest.executeBatch_waitsForWorkerStopWhenInterruptedDuringGrace`는 interrupt를 무시하고 해제 신호만 기다리는 처리기로 작업 스레드를 붙잡는다. 그 상태에서 종료 유예 중인 호출 스레드를 interrupt한다. 작업 스레드를 풀기 전 500ms 동안 `FAILED` 저장이 없고, 풀어 준 뒤에 `FAILED`가 저장되며, 반환 뒤 호출 스레드의 interrupt 상태가 남아 있다. interrupt에 유예를 끝내는 변이와 interrupt 상태를 되돌리지 않는 변이를 각각 넣으면 이 테스트가 실패한다(변이 확인).
- `BatchPropertiesTest`는 `ApplicationContextRunner`로 `BatchConfiguration`을 띄운다. `PT0S`, `-PT1S`, `PT10000000000000000S`이면 시작이 실패하고 근본 원인이 `IllegalArgumentException`이다. 값을 지정하지 않으면 `PT2H`로 시작한다. 검증을 빼면 실패해야 할 세 경우가 모두 시작에 성공해 테스트가 실패한다(변이 확인).
- `PostingSchedulerTest`는 실행 상태가 `COMPLETED`일 때만 성공 로그가 남고, `FAILED`일 때는 성공 로그 없이 실패 로그가 남는지 확인한다.

## 기각한 대안

- **반복 횟수 상한.** 재시도 정책(최대 3회)과 역할이 겹친다. 정상 작업량(회원 수 × 날짜 수)에 따라 알맞은 값이 흔들린다.
- **서킷브레이커 라이브러리 도입(Resilience4j 등).** 의존성을 추가하는 비용에 비해 얻는 것이 작다. 지금 필요한 것은 "배치가 끝난다"는 보장 하나다.
- **작업 수에 비례하는 상한.** 로직이 늘어나는 데 비해 이득이 작다. 고정 상한과 프로퍼티 조정으로 충분하다.
- **기본값 1시간.** 30일 수동 백필(요청 간격 기준 추정 90분)이 잘린다.
- **interrupt 후 작업 스레드를 기다리지 않고 바로 FAILED 기록.** 위 근거의 저장 경합이 남는다.
- **종료 유예 중 호출 스레드가 interrupt되면 바로 FAILED 저장.** 작업 스레드가 아직 도는 동안 저장하게 되어, 늦은 커밋이 `FAILED`를 덮어쓰는 경합 구간이 30초 유예를 다 쓰기 전에 열린다.
- **`batch.max-duration` 최댓값을 상수로 하드코딩.** 그 값을 고를 근거가 없는 임의 값이다. 막아야 하는 것은 대기 API가 받지 못하는 값과 0 이하 값뿐이다.

## 결과와 한계

- 재시도가 끝없이 쌓여도 큐 처리 대기는 `batch.max-duration`에서 끊기고, 최대 30초 종료 유예 뒤 `FAILED`로 끝나며 작업 스레드가 멈춘다(단위 테스트로 확인). 정상 배치는 기존처럼 `COMPLETED`로 끝난다(기존 통합 테스트 통과).
- 2시간을 넘기 시작하는 회원 수는 다음과 같다(요청 간격 기준 추정치, 느린 요청과 저장 시간은 빠져 있다). 30일 백필은 모두 성공하면 N × 30 × 2초라 120명을 넘을 때, 모두 재시도 한도까지 실패하면 N × 30 × 3 × 2초라 40명을 넘을 때 2시간을 넘는다. 7일 정기 배치는 같은 계산으로 514명, 171명이다. 메인 에이전트 답에는 "약 130명"으로 적혀 있었으나 위 계산식으로 다시 구한 값을 적는다. 상한에 걸리면 실행은 `FAILED`로 끝나고 로그로 드러난다. 그때는 프로퍼티를 올린다.
- 상한에 걸린 실행에서 처리하지 못한 작업은 버려진다. 다시 수집하려면 배치를 다시 실행해야 한다.
- 작업 스레드가 interrupt에 반응하지 않는 호출(예: 블로킹 JDBC 소켓 읽기)에 30초 넘게 묶이면, 경고 로그를 남기고 `FAILED`를 기록한다. 이 경우 작업 스레드가 나중에 커밋하는 카운터 저장(`BatchTaskProcessor`의 `batchExecutionRepository.save(execution)`)이 `FAILED`를 이전 상태로 덮어쓸 수 있다. 알려진 한계로 받아들인다. interrupt에 반응하지 않는 호출에 30초 넘게 묶인 경우에만 생기고, 막으려면 카운터 저장 경로 전체를 실행 상태와 분리해야 해서 이 PR 범위를 넘는다.
- 수동 배치 API는 실행이 `FAILED`로 끝나도 응답에 늘 `IN_PROGRESS`를 담는다. 이 PR 이전부터 있던 문제라 별도 이슈 https://github.com/leejk0924/amazon2-backend/issues/90 에서 다룬다.
- 큐 용량(1,000)보다 작업 수가 많으면 `prepareQueue()`가 작업 스레드를 띄우기 전에 `put()`에서 멈춘다. 이 대기는 상한 밖이다. 이 PR 범위 밖이라 고치지 않고 별도 이슈 https://github.com/leejk0924/amazon2-backend/issues/89 에서 다룬다.
