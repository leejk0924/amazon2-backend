# 0005. 수동 배치 응답에 실행의 최종 상태를 담는다

- Issue: #90
- PR: TBD-PLACEHOLDER
- Related: #80 (ADR 0002 배치 실행 시간 상한), PR #88 (Codex 리뷰 1회차 F3)
- 상태: 채택

## 맥락

`POST /batch`는 `BatchService.executeBatch()`가 배치를 끝까지 돌리고 돌아온 뒤에 응답한다. 그런데 응답 본문의 `status`는 고정값 `"IN_PROGRESS"`였다. 배치가 `COMPLETED`로 끝나도, ADR 0002의 실행 시간 상한을 넘겨 `FAILED`로 저장돼도 응답은 같았다. 관리자는 응답만으로 수동 배치 결과를 알 수 없었다.

정기 배치(`PostingScheduler`)는 이미 `executeBatch()`가 돌려준 실행 id로 `batch_execution` 행을 조회해 최종 상태를 읽고 있었다. 이 조회는 스케줄러 안에서 `BatchExecutionRepository`를 직접 불러 한 번만 쓰였다.

## 결정

1. `BatchService.findExecutionStatus(Long executionId)`를 추가한다. 실행 id로 행을 조회해 `status`를 `Optional<String>`으로 돌려준다.
2. `PostingController.executeBatch()`는 응답 `status`에 이 메서드로 조회한 값(`COMPLETED` 또는 `FAILED`)을 담는다. 행이 없으면 `orElseThrow()`로 예외를 낸다. 방금 만든 실행 행이 없어지는 경우는 정상 흐름에 없다.
3. HTTP 상태 코드(202)와 응답 필드 구성(`batchExecutionId`, `status`, `message`)은 바꾸지 않는다.
4. `PostingScheduler`의 상태 조회를 같은 메서드로 옮긴다. 스케줄러는 더 이상 `BatchExecutionRepository`에 의존하지 않는다. 행이 없을 때 `null`로 보고 실패 로그를 남기는 기존 동작은 그대로다.

## 근거

- 응답 계약(상태 코드와 필드)을 깨지 않고 거짓 값만 고친다. 클라이언트는 같은 필드에서 실제 결과를 읽는다.
- 조회 방식을 한곳에 둔다. 컨트롤러가 리포지토리를 직접 부르면 계층 규칙(컨트롤러는 서비스만 의존)을 어기고, 스케줄러와 같은 조회를 두 번 쓰게 된다. 서비스로 옮기면 두 호출자가 같은 조회를 쓴다.
- 저장된 행을 다시 읽으므로 응답 값은 DB에 남은 최종 상태와 같다.

## 기각한 대안

- **응답 상태 코드를 200으로 바꾸기.** 동기 호출에는 200이 더 맞지만, 프론트엔드가 202에 기대는지 확인하지 않았다. 이 이슈는 `status` 값이 틀린 문제라 상태 코드까지 바꿀 이유가 없다.
- **배치를 비동기로 돌리고 `IN_PROGRESS`를 그대로 응답하기.** 응답 의미(202, 진행 중)와 실제 동작이 맞게 되지만, 실행 스레드 관리, 단일 실행 가드(ADR 0003)와의 관계, 결과 조회 경로까지 바꿔야 한다. 이슈 범위를 크게 넘는다.
- **`executeBatch()`가 실행 id 대신 최종 상태나 실행 객체를 돌려주기.** 스케줄러와 통합 테스트 등 반환값을 id로 쓰는 호출자를 모두 바꿔야 한다. 저장된 행을 읽는 지금 방식보다 바뀌는 범위가 크다.

## 결과와 한계

- 테스트: `PostingBatchApiIntegrationTest`(Testcontainers MySQL, 실제 `BatchService`, `batch.max-duration=PT1S`)가 `POST /batch`를 호출한다. 작업 처리기를 아무 일도 하지 않게 두면 응답 `status`가 `COMPLETED`인지 본다. 작업 처리기가 작업을 계속 다시 넣게 해 상한을 넘기면 응답 `status`가 `FAILED`인지 본다. 수정 전 코드에서는 두 테스트 모두 `expected: "COMPLETED"`/`"FAILED"` `but was: "IN_PROGRESS"`로 실패했고, 수정 뒤 통과했다.
- 동기 호출인데 202 Accepted를 돌려주는 의미상 불일치는 남는다. `message`도 여전히 "배치 작업 시작됨"이다. 둘 다 응답 계약을 바꾸는 일이라 이 결정에서 다루지 않는다.
- 응답을 받으려면 배치가 끝날 때까지 기다려야 한다는 점은 그대로다. 수동 배치는 최대 31일(ADR 0004 추가 결정)과 실행 시간 상한(ADR 0002) 안에서만 오래 걸린다.
