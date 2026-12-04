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
3. 상한은 `batch.max-duration` 프로퍼티(`Duration`)로 둔다. `BatchProperties` 레코드(`@ConfigurationProperties(prefix = "batch")`)가 바인딩하고, 기본값은 `@DefaultValue("PT2H")`, 즉 2시간이다. 날짜 범위에 비례해 늘리지 않는다. 더 긴 실행이 필요하면 운영자가 프로퍼티를 올린다. 레코드의 compact constructor가 바인딩 시점에 값이 0보다 크고 `Duration.ofMillis(Long.MAX_VALUE)` 이하인지 확인한다(#91에서 하한을 1밀리초로 바꿨다. 아래 "후속 (2026-12-04, #91)" 참고). 아니면 `IllegalArgumentException`을 던지고, 애플리케이션 시작이 실패한다.
4. 도달할 수 없는 `task == null` sleep 분기를 지운다.
5. `finally`의 `executor.shutdown()`을 `shutdownNow()`로 바꾸고, 그 전에 취소 플래그도 세운다. 정상 종료 경로에서는 작업 스레드가 이미 끝나 있어 차이가 없다. 호출 스레드가 interrupt된 경로에서는 작업 스레드도 함께 멈춘다(#91에서 이 경로도 `FAILED` 저장 전에 작업 스레드를 멈추고 유예를 기다리게 바꿨다. 아래 후속 참고).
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
  4. 종료 유예. 3단계가 시간 초과로 끝났을 때와 3단계 대기 중 호출 스레드가 interrupt되었을 때, 두 경우에만 들어간다(완료 대기 중 interrupt 경로는 #91에서 추가). 작업 스레드가 멈추기를 최대 30초 기다린다. 작업 스레드가 먼저 멈추면 그 즉시 끝난다. 30초 안에 멈추지 않으면 경고 로그를 남기고 5단계로 넘어가 `FAILED`를 저장한다.
  5. 최종 상태 저장(`completeExecution()` 또는 `failExecution()`). DB 저장 시간만큼 걸린다.

  그래서 상한에 걸린 호출은 1, 2단계 시간 + `batch.max-duration` + 최대 30초 + `FAILED` 저장 시간 뒤에 돌아온다. 완료 대기 중 interrupt된 호출은 1, 2단계 시간 + interrupt까지 걸린 시간 + 최대 30초 + `FAILED` 저장 시간 뒤에 돌아온다. `batch.max-duration` + 30초는 3, 4단계만 묶는 상한이다.
- 상한을 넘었을 때 interrupt만 보내고 바로 `FAILED`를 쓰면, 아직 돌고 있는 작업 스레드가 같은 `BatchExecution` 객체를 다시 저장할 수 있다. 작업 스레드가 멈춘 뒤에 `FAILED`를 기록하면 이 경합이 없다. 대기 상한 30초는 스크래퍼 요청 한 건의 최대 시간(connect 10초 + 응답 10초)보다 길다.
- 종료 유예 중 호출 스레드가 interrupt되어도 유예를 끊지 않는다. 끊고 바로 `FAILED`를 저장하면 아직 도는 작업 스레드의 늦은 커밋(`BatchTaskProcessor`의 카운터 저장)이 `FAILED`를 이전 상태로 덮어쓸 수 있다. 이 경합은 아래 "결과와 한계"에서 30초 유예를 다 쓰고도 작업 스레드가 멈추지 않은 경우에만 받아들였다. 호출 스레드 interrupt로 유예를 끊으면 그 구간이 앞당겨 열린다. 유예는 최대 30초라 호출 반환이 그 이상 늦어지지 않는다. interrupt 신호는 버리지 않는다. `FAILED`를 저장한 뒤 되돌려서 호출한 쪽이 볼 수 있게 한다.
- `batch.max-duration` 검증은 설정을 읽는 경계인 바인딩 시점에 둔다. 0 이하 값이면 `future.get()`이 바로 시간 초과로 끝나 모든 배치가 `FAILED`가 된다. `Duration.ofMillis(Long.MAX_VALUE)`보다 큰 값이면 `toMillis()`가 `ArithmeticException`을 던진다. 이 예외는 실행 행을 저장한 뒤에 나므로 그 행이 `IN_PROGRESS`로 남는다. 잘못된 값은 배치를 돌릴 때가 아니라 애플리케이션을 시작할 때 드러나야 한다. 막는 범위는 0 이하 값과 밀리초로 표현할 수 없는 값뿐이다(#91에서 1밀리초 미만 값도 막는다).
- interrupt 플래그만 보면 작업 처리기가 interrupt를 삼켰을 때(예외를 잡고 플래그를 다시 세우지 않을 때) 루프가 멈추지 않는다. 실행별 취소 플래그는 처리기가 지울 수 없으므로, 처리기의 interrupt 처리 방식과 무관하게 다음 작업 전에 멈춘다. 지금의 `BatchTaskProcessor.requeue()`와 `NaverBlogScraper`는 interrupt를 잡은 뒤 플래그를 다시 세우지만, 루프의 정지가 이 전제에 기대지 않게 했다.
- 작업을 꺼낸 뒤 `rateLimiter.acquire()`에서 기다리는 동안 상한에 닿을 수 있다. `acquire()`는 `synchronized`라 모니터 진입 대기는 interrupt로 풀리지 않고, 진입 뒤 기다릴 시간이 0 이하면 `sleep`도 건너뛴다. 그래서 `acquire()`에서 돌아온 직후 다시 확인해, 상한 뒤에는 이미 꺼낸 작업도 처리기에 넘기지 않는다.
- 단위 테스트(`BatchServiceTest.executeBatch_failsAndStopsWorkerWhenMaxDurationExceeded`)는 처리할 때마다 같은 작업을 다시 넣는 처리기로 끝나지 않는 재시도를 만들고, 상한을 300ms로 둔다. 수정 전에는 `@Timeout(10)`에 걸려 실패했다. 수정 후에는 배치가 상한 안에 `FAILED`로 끝나고, 작업 스레드가 종료되며, 이후 처리 횟수가 늘지 않는다. 루프의 interrupt 확인만 빼도 취소 플래그가 루프를 멈추므로 이 테스트는 통과한다. 이전 판의 "interrupt 확인만 빼면 실패한다"는 서술은 취소 플래그 도입 뒤의 코드와 맞지 않아 #91에서 바로잡았다(아래 후속의 변이 표 M1).
- `BatchServiceTest.executeBatch_stopsWhenProcessorSwallowsInterrupt`는 `InterruptedException`을 잡고 버린 뒤 재큐잉하는 처리기를 쓴다. 취소 플래그 도입 전에는 루프가 멈추지 않아 `@Timeout(10)`에 걸렸다. 루프의 취소 플래그 확인만 빼면 지금도 이 테스트가 실패한다(변이 표 M2). `BatchServiceTest.executeBatch_doesNotStartPolledTaskAfterMaxDuration`은 취소 신호(작업 스레드 interrupt)를 받을 때까지 돌아오지 않고, 받으면 interrupt 상태를 남긴 채 정상 반환하는 `RateLimiter`를 쓴다. `synchronized` 모니터 진입 대기가 상한 뒤에 풀리는 경우와 같은 흐름이다. 고정 sleep 없이 "상한 뒤에 `acquire()`가 반환하는" 순서를 늘 만든다. 도입 전에는 상한 뒤 처리기가 1회 호출됐고, 지금은 0회다. `acquire()` 직후 확인만 빼면 이 테스트가 다시 실패한다(변이 표 M3).
- `BatchServiceTest.executeBatch_waitsForWorkerStopWhenInterruptedDuringGrace`는 interrupt를 무시하고 해제 신호만 기다리는 처리기로 작업 스레드를 붙잡는다. 그 상태에서 종료 유예 중인 호출 스레드를 interrupt한다. 작업 스레드를 풀기 전 500ms 동안 `FAILED` 저장이 없고, 풀어 준 뒤에 `FAILED`가 저장되며, 반환 뒤 호출 스레드의 interrupt 상태가 남아 있다. interrupt에 유예를 끝내는 변이와 interrupt 상태를 되돌리지 않는 변이를 각각 넣으면 이 테스트가 실패한다(변이 표 M4, M5, M6).
- `BatchPropertiesTest`는 `ApplicationContextRunner`로 `BatchConfiguration`을 띄운다. `PT0S`, `-PT1S`, `PT0.0005S`, `PT10000000000000000S`이면 시작이 실패하고 근본 원인이 `IllegalArgumentException`이다(`PT0.0005S`는 #91에서 추가). 값을 지정하지 않으면 `PT2H`로, `PT0.001S`이면 1밀리초로 시작한다. 검증을 빼면 실패해야 할 네 경우가 모두 시작에 성공해 테스트가 실패한다(변이 표 M12, M13, M14).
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

## 후속 (2026-12-04, #91)

- Issue: #91
- PR: #92
- Related: #80, PR #88 (Codex 리뷰 3회차 F1~F4)

### 맥락

PR #88 Codex 리뷰 3회차가 경계값과 예외 경로에서 네 가지 어긋남을 찾았다.

- F1. `PT0.0005S` 같은 1밀리초 미만 양수가 바인딩 검증을 통과한다. `toMillis()`가 0을 돌려주므로 `future.get(0, MILLISECONDS)`가 바로 시간 초과로 끝나 모든 배치가 `FAILED`가 된다.
- F2. 종료 유예 중 받은 호출 스레드 interrupt는 `FAILED` 저장 뒤에 복원했다. 저장이 예외로 끝나면 복원을 건너뛰어 interrupt 신호가 사라진다.
- F3. 위 근거 절의 "루프의 interrupt 확인만 빼면 같은 테스트가 다시 실패한다"는 서술이 취소 플래그 도입 뒤 코드와 맞지 않았다.
- F4. 종료 유예 테스트는 단언이 실패하면 작업 스레드를 풀지 못하고, 호출 스레드 합류에 상한이 없었다.

작업 완료 대기(`future.get`) 중에 호출 스레드가 interrupt되는 경로도 같은 문제를 안고 있었다. 수정 전 코드는 `catch (InterruptedException)`에서 `FAILED`를 먼저 저장하고, 작업 스레드 취소는 그 뒤 `finally`에서 했다. 작업 스레드가 아직 도는 동안 `FAILED`를 저장하므로, 상한 초과 경로가 종료 유예로 막은 늦은 커밋 경합이 이 경로에는 그대로 남아 있었다.

### 결정 (메인 에이전트)

1. `batch.max-duration`의 최소값은 1밀리초다. `BatchProperties`는 값이 `Duration.ofMillis(1)` 이상이고 `Duration.ofMillis(Long.MAX_VALUE)` 이하인지 바인딩 시점에 확인한다. 이 범위 안에서 `Duration.ofMillis(1)` 이상이라는 조건은 `toMillis()` 결과가 1 이상이라는 조건과 같다. 아니면 `IllegalArgumentException`을 던지고 애플리케이션 시작이 실패한다.
2. `FAILED` 저장을 try/finally로 감싼다. 종료 유예 중 받은 interrupt는 저장이 예외로 끝나도 `finally`에서 복원한다. 저장 예외는 그대로 호출한 쪽으로 전파된다.
3. 작업 완료 대기 중 호출 스레드가 interrupt된 경로도 상한 초과 경로와 같은 순서로 끝낸다. 순서는 취소 플래그와 작업 스레드 interrupt, 최대 30초 종료 유예 대기, `FAILED` 저장, 호출 스레드 interrupt 복원이다. 두 경로는 같은 종료 메서드(`BatchService.stopWorkerThenFail()`)를 쓴다. 두 경로의 차이는 진입할 때 호출 스레드가 이미 interrupt를 받았는지 하나라서 인자로 넘긴다.
4. 근거 절의 변이 확인 서술을 아래 표에 맞춰 고쳤다. 표에는 2026-12-04에 현재 코드로 다시 돌린 결과만 적는다.
5. 종료 유예 테스트는 호출 스레드를 시작한 직후부터의 대기와 단언을 `try`로 감싸고, 작업 스레드 해제를 `finally`에 둔다. 호출 스레드 합류는 5초로 제한하고, 합류 뒤 호출 스레드가 살아 있지 않은지 단언한다.

### 근거

- F1을 바인딩 시점에 막는 이유는 위 근거 절의 `batch.max-duration` 검증과 같다. 잘못된 값은 배치를 돌릴 때가 아니라 시작할 때 드러나야 한다. 하한 비교는 `toMillis()`를 직접 부르지 않고 `Duration.ofMillis(1)`과 `compareTo`로 한다. 아주 큰 음수(예: `-PT10000000000000000S`)에서 `toMillis()`는 `ArithmeticException: long overflow`를 던진다(jshell로 확인). 그러면 근본 원인이 `IllegalArgumentException`이 아니게 된다.
- F2. 호출한 쪽은 interrupt 상태로 종료 요청을 알아챈다. 저장 예외가 그 신호까지 지우면 안 된다. 복원을 `finally`에 두면 저장 성공과 실패 모두에서 신호가 남는다.
- 결정 3. 늦은 커밋 경합은 interrupt를 어디서 받았는지와 상관없다. 작업 스레드가 도는 동안 `FAILED`를 저장하면 생긴다. 그래서 interrupt 경로도 작업 스레드를 먼저 멈추고 유예를 기다린다. 이 경로의 호출 반환은 최대 30초 늦어진다. 종료 유예 중 interrupt를 받아도 유예를 끊지 않는다는 위 결정과 같은 값을 치른다. 종료 메서드를 하나로 합친 것은 경로마다 순서를 따로 적은 것이 이번 어긋남의 원인이었기 때문이다.
- 결정 2와 3은 아래 테스트로 확인한다. 세 테스트는 interrupt를 무시하고 해제 신호만 기다리는 처리기로 작업 스레드를 붙잡는다.
  - `BatchServiceTest.executeBatch_stopsWorkerBeforeFailingWhenInterruptedWhileWaiting`. 상한을 1분으로 두고 작업 스레드가 처리기에 들어간 뒤 호출 스레드를 interrupt한다. 작업 스레드가 1초 안에 interrupt를 받고, 그 뒤 500ms 동안 `FAILED` 저장이 없어야 한다. 풀어 준 뒤에는 `FAILED`가 저장되고 호출 스레드의 interrupt 상태가 남아 있어야 한다. 수정 전 코드에서는 500ms 안에 `FAILED`가 저장되어 실패했다.
  - `BatchServiceTest.executeBatch_restoresInterruptWhenFailedSaveThrows`. 종료 유예 중 호출 스레드를 interrupt하고, `FAILED` 저장에서 `IllegalStateException`을 던진다. 호출 스레드는 그 예외를 받고, 그때 interrupt 상태가 남아 있어야 한다. 수정 전 코드에서는 interrupt 상태가 `false`여서 실패했다. 이 테스트는 호출 스레드의 interrupt 플래그가 지워진 것(유예 대기에서 `InterruptedException`으로 소비된 것)을 본 뒤에 작업 스레드를 푼다. 먼저 풀면 `awaitTermination`이 interrupt를 보기 전에 끝날 수 있다. 그러면 플래그가 소비되지 않고 남아 수정 전 코드에서도 통과한다.
  - `BatchPropertiesTest`의 `PT0.0005S` 입력은 수정 전 코드에서 시작에 성공해 실패했다. `PT0.001S` 입력은 1밀리초로 시작한다.

### 변이 확인 (2026-12-04, 현재 코드로 재실행)

`BatchServiceTest`, `BatchPropertiesTest`, `PostingSchedulerTest`를 돌렸다. 각 변이는 한 번에 하나만 넣고, 돌린 뒤 되돌렸다.

| ID | 변이 | 실패한 테스트 |
|---|---|---|
| M1 | 작업 루프의 interrupt 확인 제거(취소 플래그만 확인) | 없음 |
| M2 | 작업 루프의 취소 플래그 확인 제거(interrupt만 확인) | `executeBatch_stopsWhenProcessorSwallowsInterrupt` |
| M3 | `acquire()` 직후 확인 제거 | `executeBatch_doesNotStartPolledTaskAfterMaxDuration` |
| M4 | 종료 유예 중 interrupt를 받으면 유예 종료 | `executeBatch_waitsForWorkerStopWhenInterruptedDuringGrace`, `executeBatch_restoresInterruptWhenFailedSaveThrows` |
| M5 | interrupt 복원 전부 제거 | `executeBatch_waitsForWorkerStopWhenInterruptedDuringGrace`, `executeBatch_restoresInterruptWhenFailedSaveThrows`, `executeBatch_stopsWorkerBeforeFailingWhenInterruptedWhileWaiting` |
| M6 | 종료 유예 중 받은 interrupt만 복원하지 않음 | `executeBatch_waitsForWorkerStopWhenInterruptedDuringGrace`, `executeBatch_restoresInterruptWhenFailedSaveThrows` |
| M7 | 완료 대기 중 받은 interrupt만 복원하지 않음 | `executeBatch_stopsWorkerBeforeFailingWhenInterruptedWhileWaiting` |
| M8 | interrupt 복원을 `finally` 밖, 저장 뒤로 옮김 | `executeBatch_restoresInterruptWhenFailedSaveThrows` |
| M9 | 종료 유예 대기 제거 | `executeBatch_waitsForWorkerStopWhenInterruptedDuringGrace`, `executeBatch_restoresInterruptWhenFailedSaveThrows`, `executeBatch_stopsWorkerBeforeFailingWhenInterruptedWhileWaiting` |
| M10 | 완료 대기 중 interrupt 경로를 수정 전 순서로 되돌림(interrupt 복원 뒤 바로 `FAILED` 저장) | `executeBatch_stopsWorkerBeforeFailingWhenInterruptedWhileWaiting` |
| M11 | `executeBatch()`의 `finally`에서 `cancelWorker()` 제거 | 없음 |
| M12 | 하한 검사를 1밀리초 대신 양수 검사로 | `BatchPropertiesTest` `PT0.0005S` |
| M13 | 상한 검사 제거 | `BatchPropertiesTest` `PT10000000000000000S` |
| M14 | 검증 전체 제거 | `BatchPropertiesTest` `PT0S`, `-PT1S`, `PT0.0005S`, `PT10000000000000000S` |

- M1이 잡히지 않는 이유. 지금 작업 스레드를 interrupt하는 곳은 `cancelWorker()`의 `shutdownNow()` 하나이고, 이 메서드는 그 전에 취소 플래그를 세운다. 그래서 루프의 interrupt 확인은 지금 코드에서 취소 플래그 확인과 같은 때에 참이 된다.
- M11이 잡히지 않는 이유. 상한 초과와 interrupt 경로는 `stopWorkerThenFail()`에서 이미 작업 스레드를 멈춘다. 정상 종료와 `ExecutionException` 경로에서는 작업이 끝나 있다. 이 경우 `finally`가 하는 일은 남은 executor 스레드를 정리하는 것이다. 테스트는 executor 스레드가 남는지 보지 않는다.

### 기각한 대안

- **하한을 `toMillis() < 1`로 직접 검사.** 아주 큰 음수에서 `toMillis()`가 `ArithmeticException`을 던져 근본 원인이 `IllegalArgumentException`이 아니게 된다.
- **1밀리초 미만 값을 1밀리초로 올려 쓰기.** 설정 오류를 숨긴다. 잘못된 값은 시작할 때 드러낸다는 위 결정과 어긋난다.
- **`future.get()`을 나노초 단위로 기다려 1밀리초 미만도 허용.** 2시간 단위 배치 상한에 1밀리초 미만 값을 쓸 운영상 이유가 없다. 표현 가능한 최댓값도 `Duration.ofNanos(Long.MAX_VALUE)`(약 292년)로 바뀌어 상한 검증을 다시 정해야 한다.
- **interrupt 경로는 유예 없이 작업 스레드만 interrupt하고 바로 `FAILED` 저장.** 늦은 커밋 경합이 남는다. 상한 초과 경로에서 기각한 "interrupt 후 바로 FAILED 기록"과 같은 이유다.
- **두 경로에 종료 순서를 각각 적어 두기.** 이번 어긋남이 그렇게 생겼다. 한 경로를 고치면 다른 경로가 따라오지 않는다.
- **저장 예외 테스트에서 고정 sleep 뒤 작업 스레드 해제.** interrupt 소비 시점을 보장하지 못해 수정 전 코드에서도 통과할 수 있다. 호출 스레드의 interrupt 플래그가 지워질 때까지 기다리는 쪽이 결정적이다.

### 결과와 한계

- 1밀리초 미만 `batch.max-duration`은 시작할 때 거부된다.
- 호출 스레드가 interrupt로 끝나는 두 경로(완료 대기 중, 종료 유예 중) 모두 작업 스레드를 먼저 멈춘 뒤 `FAILED`를 저장한다. 저장이 예외로 끝나도 interrupt 상태가 남는다.
- 완료 대기 중 interrupt를 받은 호출도 최대 30초 늦게 돌아온다.
- 두 경로 모두 30초 유예 안에 작업 스레드가 멈추지 않으면, 유예가 끝난 뒤 경고 로그를 남기고 작업 스레드가 아직 도는 상태에서 `FAILED`를 저장한다. 호출 스레드의 interrupt 상태는 이때도 되돌린다.
- 30초 유예를 넘겨 멈추지 않는 작업 스레드의 늦은 저장은 위 "결과와 한계"의 알려진 한계 그대로다.
- 변이 M1과 M11은 테스트가 잡지 않는다. 이유는 위 변이 확인 절에 적었다. 둘 다 이 이슈 범위 밖이라 코드는 그대로 둔다.
