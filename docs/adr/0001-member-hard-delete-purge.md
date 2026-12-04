# 0001. 회원 영구 삭제 시 연관 데이터를 명시적으로 선삭제한다

- Issue: #78
- PR: #84
- Related: #77 (배치 재시도 오류로 posting_error 무한 증가)
- 상태: 채택

## 맥락

`MemberService.hardDelete()`는 소프트 삭제된 회원의 `member` 행만 지웠다. 운영 스키마(Flyway V1.0~V1.4)에는 `member.id`를 참조하는 FK가 네 개 있다.

| 테이블 | 제약 |
|---|---|
| posting | fk_posting_member |
| posting_error | fk_posting_error_member |
| posting_dead_letter | fk_posting_dead_letter_member |
| monthly_posting_summary | fk_monthly_summary_member |

어느 하나라도 해당 회원의 행이 남아 있으면 `Cannot delete or update a parent row`로 삭제가 실패하고, 회원 탈퇴와 개인정보 파기가 끝나지 않는다.

기존 통합 테스트는 Hibernate `ddl-auto=create-drop`으로 스키마를 만든다. 엔티티가 `Long memberId`만 들고 있어 이 스키마에는 FK가 없다. 그래서 이 버그가 테스트에서 드러나지 않았다.

이슈의 "논의 필요 사항"(CASCADE 적용, 파기 이력, 집계 테이블 익명화)은 메인 에이전트가 답했다. 아래 결정이 그 답이다.

## 결정

1. `hardDelete()`는 같은 트랜잭션 안에서 `member_id`를 참조하는 네 테이블의 행을 먼저 지우고, 그다음 `member`를 지운다.
2. 스키마는 바꾸지 않는다. `ON DELETE CASCADE`를 도입하지 않는다.
3. 집계 테이블(`monthly_posting_summary`)도 익명화하지 않고 지운다.
4. 파기 이력은 별도 테이블 없이 로그 한 줄(`[MEMBER] 회원 영구 삭제 완료 - memberId={}`)로 남긴다. 이 로그는 트랜잭션이 커밋된 뒤(`TransactionSynchronization.afterCommit`)에 한 번만 기록한다. 롤백되면 남기지 않는다. 닉네임 같은 개인정보는 로그에 넣지 않는다.
5. 도메인 의존 방향(posting → category → member)을 지키려고 member는 posting 리포지토리를 직접 쓰지 않는다. 기존 `CategoryValidationPort` 패턴을 따라 `common/port/MemberDataPurgePort`를 두고, posting 도메인의 `PostingMemberDataPurgeAdapter`가 구현한다.
6. 삭제는 리포지토리별 JPQL 일괄 삭제(`@Modifying @Query`)로 한다. `member` 삭제 뒤 `flush()`해서 FK 오류가 커밋 시점이 아니라 `hardDelete()` 안에서 드러나게 한다. 파기 완료 로그는 flush 순서와 상관없이 커밋 후에만 기록된다(결정 4).
7. 재현 테스트는 Flyway 마이그레이션으로 만든 운영 스키마 위에서 돈다(`MemberHardDeleteIntegrationTest`, `ddl-auto=none` + 테스트 전용 Flyway 빈).
8. 상태 확인부터 파기까지 회원 행을 비관적 쓰기 잠금으로 보호한다. `hardDelete()`는 `MemberRepository.findByNicknameWithLock`(`@Lock(PESSIMISTIC_WRITE)`, MySQL `SELECT ... FOR UPDATE`)으로 회원을 조회한다. 복구가 먼저 커밋되면 잠금 조회가 최신 상태를 읽어 `MEMBER_NOT_DELETED`로 거절한다. 영구 삭제가 먼저 잠그면 복구는 커밋을 기다린 뒤 회원을 찾지 못한다. 이 마지막 문장은 #85에서 복구도 같은 잠금 조회를 쓰게 한 뒤에야 맞게 되었다(아래 후속 섹션).

## 근거

- 마이그레이션 없이 가장 작은 변경으로 파기를 끝낼 수 있다.
- 삭제 대상과 순서가 어댑터 한 곳에 코드로 드러나서 검증하기 쉽다.
- 포트/어댑터는 이미 member → category 사이에 쓰는 패턴이라 새 개념을 들이지 않는다. 동기 호출이라 같은 트랜잭션에 묶이고, 실패하면 전부 롤백된다.
- 엔티티별 로드 후 삭제(파생 `deleteBy...`) 대신 일괄 삭제를 쓰면 행 수만큼 쿼리가 늘지 않는다. 특히 #77로 쌓인 `posting_error`가 많을 때 유리하다.
- 이 로그가 파기 이력이므로 실제로 커밋된 파기만 기록해야 한다. 커밋 후 콜백에 두면 롤백된 파기는 이력에 남지 않는다(통합 테스트로 확인).
- 수정 전 재현 테스트는 `fk_monthly_summary_member` 위반으로 실패했고, 수정 후 통과한다.
- 이 PR로 파기 범위가 회원 한 행에서 네 테이블까지 넓어져, 복구와 경합했을 때 잃는 데이터가 커졌다. 잠금 없이 읽은 삭제 상태로 파기하면 그사이 복구된 활성 회원과 그 데이터를 지울 수 있다. 경합 통합 테스트(`hardDelete_afterConcurrentRestoreCommitted_keepsActiveMemberAndData`)는 잠금 조회 도입 전 실패(활성 회원 삭제)했고, 도입 후 통과한다.

## 기각한 대안

- **DB `ON DELETE CASCADE`.** 운영 로그 테이블과 개인정보 테이블에 서로 다른 삭제 정책이 스키마 수준에서 섞인다. 마이그레이션도 필요하다. 삭제 범위가 코드에서 보이지 않게 된다.
- **집계 테이블 익명화.** `monthly_posting_summary.member_id`를 nullable로 바꾸는 스키마 변경이 필요하다. 통계 보존 요구가 이슈에서 확정되지 않았다.
- **커밋 전에 완료 로그 기록.** `flush()` 뒤에 바로 로그를 쓰면 바깥 트랜잭션이나 커밋 단계에서 롤백돼도 로그가 남는다. 파기되지 않은 회원이 파기된 것처럼 거짓 이력이 생긴다.
- **파기 이력 전용 테이블.** 이슈가 요구한 범위를 넘고 마이그레이션이 필요하다. 지금은 로그 한 줄로 충분하다고 판단했다.
- **도메인 이벤트(`ApplicationEventPublisher`)로 연결.** 동작은 같지만 삭제 순서가 리스너 뒤로 숨는다. 이미 있는 포트 패턴보다 따라가기 어렵다.
- **member가 posting 리포지토리를 직접 주입.** 하네스 의존 방향 규칙 위반이다.
- **조건부 삭제(`DELETE FROM member WHERE id = ? AND deleted = true`, 영향 행 수 확인).** 연관 테이블을 먼저 지운 뒤에야 실패를 알 수 있어 롤백 범위는 잠금과 같고, 쿼리만 늘어난다.
- **낙관적 잠금(`@Version`).** 버전 컬럼을 추가하는 스키마 변경이 필요하다.
- **기존 통합 테스트 스키마에 FK를 ALTER로 덧붙이기.** 마이그레이션 SQL을 테스트에 복제하게 되어 운영 스키마와 어긋날 수 있다. Flyway로 실제 마이그레이션을 돌리는 쪽을 택했다.

## 결과와 한계

- 연관 데이터가 있는 회원도 영구 삭제된다. 다른 회원의 데이터는 그대로 남는다(통합 테스트로 확인).
- 새로 `member_id`를 참조하는 테이블이 생기면 `PostingMemberDataPurgeAdapter`(또는 해당 도메인의 새 어댑터)에 삭제를 추가해야 한다. 빠뜨리면 FK 오류로 다시 실패한다. `MemberHardDeleteIntegrationTest`의 테이블 목록도 함께 늘려야 한다.
- 로그는 영구 저장소가 아니다. 법적 파기 증빙이 필요해지면 별도 이력 테이블을 다시 검토한다.
- 영구 삭제와 동시에 배치가 같은 회원의 행을 새로 넣으면 FK 오류로 트랜잭션이 롤백된다. 재시도하면 끝난다. 동시성 제어는 이번 범위가 아니다.
- `MemberHardDeleteIntegrationTest`는 별도 Spring 컨텍스트와 MySQL 컨테이너를 하나 더 띄워 테스트 시간이 조금 늘어난다.

## 후속 (2026-12-04, #85)

- Issue: #85
- PR: #TBD
- Related: #78, PR #84 (Codex 리뷰 3회차 F1, F2)

### 맥락

결정 8은 영구 삭제만 잠금 조회로 바꿨다. 복구(`restore`)는 여전히 잠금 없는 `findByNickname`으로 읽었다. 영구 삭제가 회원 행을 잠근 동안 복구가 들어오면, 복구는 커밋 전 스냅숏에서 소프트 삭제된 행을 읽고 상태를 바꾼다. 커밋 시점의 UPDATE는 잠금을 기다리다가 영구 삭제가 커밋되면 갱신 행 수 0으로 끝난다. Hibernate는 이를 `ObjectOptimisticLockingFailureException`(`Batch update returned unexpected row count from update 0`)으로 던지고, 응답은 404가 아니라 서버 오류가 된다. 새 통합 테스트로 이 예외를 실제로 재현했다. 결정 8의 "복구는 커밋을 기다린 뒤 회원을 찾지 못한다"는 그때까지 실제 동작과 달랐다.

기존 경합 테스트는 "다른 연결에서 1초 넘게 실행 중인 쿼리가 있다"를 잠금 대기로 간주했다. 무관한 느린 쿼리로도 조건이 참이 되어, 의도한 경합 없이 통과할 수 있었다(F2).

### 결정

1. `MemberService.restore`도 `findByNicknameWithLock`(`PESSIMISTIC_WRITE`)으로 회원을 읽는다. 영구 삭제가 먼저 커밋되면 복구의 잠금 조회는 행을 찾지 못해 `MEMBER_NOT_FOUND`(404)로 끝난다. 복구가 먼저 잠그면 기존 결정 8대로 영구 삭제가 `MEMBER_NOT_DELETED`로 거절된다.
2. 경합 테스트의 대기 조건은 member 테이블의 행 잠금을 실제로 기다리는 트랜잭션이 있는지(`performance_schema.data_locks`, `LOCK_TYPE = 'RECORD'`, `LOCK_STATUS = 'WAITING'`)로 확인한다.
3. 테스트에서 행 잠금 대기를 확인하는 방법. 테스트 DB 사용자 `test`는 `performance_schema.data_locks` 조회(SELECT 거부)와 `information_schema.INNODB_TRX` 조회(PROCESS 권한 필요) 모두 권한이 없었다. 둘 다 실행해 확인했다. 메인 에이전트의 답에 따라 대기 확인 헬퍼만 같은 테스트 컨테이너의 root 연결로 `data_locks`를 조회한다. root 연결은 헬퍼 안에서 열고 try-with-resources로 닫는다. 비밀번호는 `MySQLContainer` 빈에서 얻는다. 애플리케이션 DataSource와 공유 테스트 설정은 바꾸지 않는다.

### 근거

- 두 작업이 같은 행을 같은 방식으로 잠가야 순서와 관계없이 결과가 정해진다. 변경은 조회 한 줄이다.
- 수정 전 새 통합 테스트(`restore_whileHardDeleteHoldsLock_respondsNotFoundAfterHardDeleteCommitted`)는 `ObjectOptimisticLockingFailureException`으로 실패했고, 수정 후 404 `MEMBER_NOT_FOUND`로 통과한다.
- `data_locks`의 WAITING 행은 InnoDB가 실제로 잠금을 기다리는 경우에만 생긴다. 실행 시간만 보는 조건과 달리 느린 무관 쿼리로는 참이 되지 않는다.
- root 연결은 이 테스트 클래스의 한 헬퍼에만 머문다. 다른 통합 테스트의 DB 권한은 그대로다.

### 기각한 대안

- **복구에서 갱신 예외를 잡아 404로 바꾸기.** 잠금 없이 읽은 낡은 상태로 결정을 내리는 원인은 그대로 두고 증상만 가린다.
- **낙관적 잠금(`@Version`).** 버전 컬럼을 추가하는 스키마 변경이 필요하다.
- **공유 테스트 컨테이너에서 `test` 사용자 권한 확대(PROCESS, performance_schema SELECT).** 모든 통합 테스트의 DB 권한이 바뀐다.
- **`information_schema.PROCESSLIST`로 대상 쿼리가 실행 중인지만 확인.** 권한 없이 보이지만 실제 잠금 대기의 증거가 아니어서 F2의 오인 가능성을 없애지 못한다.

### 결과와 한계

- 영구 삭제와 복구는 어느 쪽이 먼저 잠그든 정해진 오류 코드로 끝난다. 영구 삭제가 먼저면 복구는 404, 복구가 먼저면 영구 삭제는 `MEMBER_NOT_DELETED`.
- 복구도 행 잠금을 잡으므로 같은 회원에 대한 복구 요청끼리도 직렬화된다. 회원 단위 요청이라 대기 시간은 짧다고 본다(추정, 측정하지 않음).
- 대기 확인 헬퍼는 Testcontainers MySQL이 root 비밀번호를 설정한 사용자 비밀번호와 같게 둔다는 동작에 기댄다. 이 동작이 바뀌면 헬퍼가 접속에 실패하고 테스트가 실패로 드러난다.
- `update`, `delete`(소프트 삭제)도 잠금 없이 읽고 갱신한다. 영구 삭제와 겹치면 같은 갱신 예외가 날 수 있다(코드를 읽어 추론, 재현하지 않음). 이번 이슈 범위 밖이다.
