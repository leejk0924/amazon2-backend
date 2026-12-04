# 0003. 배치 실행을 프로세스 안에서 한 번에 하나로 제한한다

- Issue: #81
- PR: #93
- Related: #77, #80 (ADR 0002 배치 실행 시간 상한), #91
- 상태: 채택

## 맥락

`BatchService.executeBatch()`의 진입점은 두 곳이다. 수동 트리거 `POST /batch`(`PostingController`)와 주간 스케줄러 `PostingScheduler`다. 두 진입점 사이에도, 수동 요청끼리도 동시 실행을 막는 장치가 없었다. `POST /batch`는 배치가 끝날 때까지 요청 스레드를 붙잡기 때문에, 첫 요청이 돌아오기 전에 두 번째 요청이 들어오면 실행 두 개가 겹친다.

각 실행은 자기 큐를 단일 작업 스레드로 처리하므로 실행 내부는 안전하다. 그러나 실행 두 개가 겹치면 같은 (회원, 날짜, 요일) 조합을 동시에 처리한다. `posting`, `posting_error` 등 배치가 쓰는 테이블에는 실행 간 동시 접근을 막는 잠금이나 유니크 제약이 없어 중복 처리나 덮어쓰기가 생길 수 있다.

## 결정

1. `BatchService`에 인스턴스 필드 `AtomicBoolean running`을 둔다. `executeBatch()`는 맨 처음 `running.compareAndSet(false, true)`로 가드를 잡는다. 실패하면 기다리지 않고 `BatchAlreadyRunningException`을 던진다. 가드를 잡으면 기존 실행 로직(`runBatch()`로 옮김)을 `try`로 감싸고 `finally`에서 `running.set(false)`로 푼다.
2. 가드 확인은 `batch_execution` 행을 만들기 전에 한다. 거절된 호출은 실행 기록을 남기지 않는다. 실행 기록 생성(`createExecution`)이 예외로 끝나도 `finally`가 가드를 푼다.
3. `BatchAlreadyRunningException`은 `PostingException`의 하위 클래스이고, 새 에러 코드 `PostingErrorCode.BATCH_ALREADY_RUNNING`(409 Conflict, "이미 실행 중인 배치가 있습니다")을 쓴다.
4. 수동 트리거 `POST /batch`는 컨트롤러를 바꾸지 않는다. 예외가 기존 `ApiControllerAdvice`의 `RestApiException` 처리로 가서 409와 `{"code":"BATCH_ALREADY_RUNNING", ...}` 응답이 된다.
5. `PostingScheduler`는 `BatchAlreadyRunningException`을 따로 잡아 정기 배치를 건너뛰고 `WARN` 로그(`[SCHEDULER] Weekly batch skipped - another batch is already running`)를 남긴다. 그 밖의 예외는 기존대로 에러 로그로 남긴다.
6. DB의 `IN_PROGRESS` 상태로는 막지 않는다.

## 근거

- 현재 배포는 단일 인스턴스다. 같은 JVM 안의 실행만 막으면 겹침이 생기지 않는다. Spring 빈 `BatchService`는 싱글턴이므로 인스턴스 필드 하나가 프로세스 전체의 가드가 된다.
- `AtomicBoolean.compareAndSet`은 확인과 획득이 원자적이라 확인과 생성 사이 경합이 없다. 기다리지 않으므로 거절이 바로 돌아온다.
- `ReentrantLock.tryLock()`도 같은 일을 하지만 소유 스레드, 재진입 같은 필요 없는 의미를 더한다. 가드는 같은 스레드의 `finally`에서 풀리므로 불리언 하나로 충분하다.
- 스케줄러는 건너뛴 사실만 알리면 된다. 수동 실행이 이미 같은 일을 하고 있으므로 실패로 기록할 이유가 없다. 그래서 `ERROR`가 아니라 `WARN`이다.
- 거절을 전용 예외 타입으로 표현하면 스케줄러가 `catch` 한 줄로 구분할 수 있다. `PostingException`을 잡고 에러 코드를 비교하는 방식은 일반 실패 로그를 두 번 써야 한다.

## 기각한 대안

- **DB `IN_PROGRESS` 행 확인.** 확인과 새 행 생성 사이에 경합이 있다. 프로세스가 비정상 종료되면 `IN_PROGRESS` 행이 남아 이후 배치를 영구히 막을 수 있다. 이를 풀려면 만료 판정이나 수동 정리가 따로 필요하다.
- **분산 락(Redis 등).** 아직 그런 인프라가 없고 다중 인스턴스 배포 계획도 없다. 지금 들이면 쓰지 않는 복잡도만 늘어난다.
- **(회원, 날짜, 요일) 유니크 제약.** 이슈 본문이 병렬화 전에는 필수가 아니라고 했다. 실행 단위 가드만으로 겹침 자체가 생기지 않는다.
- **두 번째 실행을 기다리게 하기.** 배치는 최대 `batch.max-duration`(기본 2시간)까지 돈다. 그동안 HTTP 요청이나 스케줄러 스레드를 붙잡아 두면 안 된다. 기다린 뒤 같은 기간을 다시 수집할 이유도 없다.

## 결과와 한계

- 테스트: `BatchServiceTest`에 실행 중 두 번째 호출 거절(실행 기록이 하나만 생김), 완료 뒤 재실행, 예외로 끝난 뒤 재실행 세 경우를 더했다. `PostingControllerTest`(standalone MockMvc + `ApiControllerAdvice`)는 `POST /batch`가 409와 `BATCH_ALREADY_RUNNING` 코드를 돌려주는지 본다. `PostingSchedulerTest`는 건너뛸 때 `WARN` 로그만 남고 실패 로그가 없는지 본다.
- 변이 확인: `finally`의 `running.set(false)`를 지우면 재실행 테스트 2건이 실패했다. 가드 확인을 지우면 거절 테스트가 실패했다.
- 다중 인스턴스로 배포하면 이 가드는 인스턴스마다 따로 있어 겹침을 막지 못한다. 그때는 분산 락이나 DB 수준 잠금이 필요하다.
- 상한 초과나 interrupt 경로에서 작업 스레드가 interrupt를 무시하고 30초 종료 유예(ADR 0002) 안에 멈추지 않으면, `executeBatch()`는 그대로 돌아오고 가드도 풀린다. 이때 다음 배치가 멈추지 않은 작업 스레드와 겹칠 수 있다. 정상적인 처리기는 interrupt에 반응하므로 이 PR에서는 다루지 않는다.
