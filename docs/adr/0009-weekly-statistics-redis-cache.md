# 0009. 주간 통계는 Redis에 캐시하고 배치 완료 시 수집 주를 다시 채운다

- Issue: #67
- PR: #100
- Related: #66, PR #99 (ADR 0008 Redis 선택 의존)
- 상태: 채택

## 맥락

주간 통계 API(`GET /api/postings/weekly-statistics`)는 요청마다 회원 수와 그 주의 포스팅 전체를 DB에서 읽어 합계를 낸다. 주간 데이터는 매주 배치가 채운 뒤 거의 바뀌지 않으므로 같은 주를 반복 조회하면 같은 쿼리를 되풀이한다.

ADR 0008은 Redis를 선택 의존으로 들였다. Redis 서버가 없어도 애플리케이션이 떠야 하고, `RedisTemplate`의 값 역직렬화는 `com.jk.amazon2.`와 `java.` 하위 타입만 허용한다.

## 결정

1. 캐시하는 값은 그 주의 포스팅 집계뿐이다. 새 빈 `WeeklyPostingSummaryService`가 클래스에 `@CacheConfig(cacheNames = "statistics:weekly")`를 두고, `getSummary(weekStartDate)`에 `@Cacheable(key = "#weekStartDate.toString()")`을 붙인다. 캐시 접두사는 `캐시 이름 + ":"`이라 Redis 키는 `statistics:weekly:2025-01-06` 형식이다. 캐시 값은 `WeeklyPostingSummary(totalPostingCount, activeMemberCount)` record다.
2. 응답 조립은 `StatisticsService.getWeeklyStatistics(weekStartDate)`가 한다. 월요일인지 검사하고, 주입된 `WeeklyPostingSummaryService` 프록시로 집계를 받고, 현재 비삭제 회원 수(`countByDeletedFalse`)를 매번 DB에서 읽어 평균과 함께 `WeeklyStatisticsResponse`를 만든다. 전체 회원 수는 캐시하지 않는다. 이 메서드에서는 `@Transactional(readOnly = true)`을 뗐다. 집계 조회는 자기 트랜잭션을 갖고, 캐시에서 온 집계와 지금의 회원 수는 어차피 한 스냅샷이 아니다.
3. 새 `CacheConfig`가 `@EnableCaching`과 `RedisCacheManager` 빈을 둔다. 기본 캐시 설정은 TTL 14일, `enableTimeToIdle()`, 위 접두사, 값 직렬화기다.
4. 캐시 쓰기는 `RedisCacheWriter.create(connectionFactory, writer -> writer.immediateWrites())`로 즉시 쓰기를 켠다.
5. `CacheConfig`는 `CachingConfigurer.errorHandler()`로 Spring의 `LoggingCacheErrorHandler`를 돌려준다. 캐시 조회, 저장, 삭제 오류는 WARN 로그만 남기고, 조회 오류는 캐시 미스로 처리되어 원래 메서드(DB 조회)가 실행된다.
6. 값 직렬화기는 `RedisConfig`의 `redisValueSerializer` 빈 하나로 모은다. `RedisTemplate`과 `RedisCacheManager`가 같은 빈을 주입받는다. 허용 타입 목록은 ADR 0008 그대로다.
7. 캐시 워밍. `BatchService`가 실행을 `COMPLETED`로 저장한 직후, 배치 시작일이 속한 주의 월요일(`previousOrSame(MONDAY)`)을 구한다. 그 주에 대해 `WeeklyPostingSummaryService.refreshSummary`(`@CachePut`)를 부른다. 이 메서드는 캐시를 읽지 않고 항상 DB에서 새로 집계해 같은 키를 TTL 14일로 덮어쓴다. `FAILED`로 끝나면 워밍하지 않는다. 워밍 중 예외는 WARN 로그만 남기고 배치 결과와 반환값에 영향을 주지 않는다.

## 근거

- 회원 수를 캐시에서 뺀 이유(PR #100 리뷰 F3). 응답 전체를 캐시하면 회원을 추가하거나 삭제해도 캐시된 주의 전체 회원 수가 그대로다. time-to-idle 때문에 자주 조회되는 과거 주는 그 값을 계속 돌려준다. 회원 수는 `countByDeletedFalse` 한 번이라 매번 읽어도 비용이 작다. 무거운 쪽은 그 주 포스팅 전체를 읽는 집계다.
- 집계를 별도 빈에 둔 이유. 같은 클래스 안의 호출은 Spring 프록시를 거치지 않아 `@Cacheable`이 걸리지 않는다. `StatisticsService`가 자기 메서드를 부르는 구조로는 집계만 캐시할 수 없다.
- 워밍을 `@CachePut`으로 바꾼 이유(PR #100 리뷰 F2). 처음 구현은 삭제 후 조회였다. 오류 처리기가 삭제 오류를 로그만 남기고 삼키므로, 삭제가 한 번 실패하면 이어지는 조회가 남아 있는 옛 값에 히트하고 time-to-idle로 그 TTL을 14일로 늘린다. `@CachePut`은 삭제에 기대지 않고 새 값을 쓴다. 쓰기가 실패하면 옛 값이 남지만 TTL을 늘리지는 않는다.
- time-to-idle. 프로젝트의 Spring Data Redis 4.0.0 jar에 `RedisCacheConfiguration.enableTimeToIdle()`이 있다(javap로 확인). 켜면 캐시 조회가 만료 시간을 다시 설정하는 `GETEX`로 읽어서, 조회할 때마다 남은 TTL이 14일로 돌아간다. 수동으로 TTL을 갱신하는 코드가 필요 없다.
- 즉시 쓰기. Spring Data Redis 4.0의 `DefaultRedisCacheWriter`는 비동기 조회를 지원하는 드라이버(Lettuce)에서 기본으로 `put`과 `evict`를 비동기로 보낸다(`immediateWrites` 기본값 false, 소스로 확인). 처음 구현에서 통합 테스트가 `@Cacheable` 호출 직후 Redis 키를 읽었을 때 값이 없었고, 배치가 끝난 직후에도 값이 없었다. 이슈의 목표는 "사용자 조회 전에 캐시가 준비된 상태 보장"이다. 즉시 쓰기를 켜면 배치가 반환될 때 캐시가 이미 채워져 있다. 비동기 쓰기의 실패는 `CompletableFuture` 안에서 끝나 오류 처리기에 닿지 않는데, 즉시 쓰기는 쓰기 오류도 오류 처리기로 보낸다.
- 오류 처리기. Redis가 선택 의존이므로 Redis가 없거나 장애일 때 통계 API가 실패하면 안 된다. Spring 기본 처리기(`SimpleCacheErrorHandler`)는 캐시 예외를 그대로 던진다. `LoggingCacheErrorHandler`는 Spring이 제공하는 "로그만 남기고 진행" 구현이라 새 클래스를 만들 필요가 없다.
- 키를 `#weekStartDate.toString()`으로 둔 이유. 키 형식을 캐시의 변환 서비스 설정에 맡기지 않고 `LocalDate`의 ISO 문자열(`2025-01-06`)로 고정한다. 이슈가 정한 키 형식이 그대로 Redis에 남는지 테스트가 확인한다.
- 워밍 위치. 배치 완료를 아는 곳은 `BatchService.runBatch`의 `completeExecution` 직후 한 곳이다. `StatisticsUpdateEvent`는 회원 한 명의 한 주 포스팅이 저장될 때마다 발행되는 월별 집계용 이벤트라 배치 완료 신호가 아니다. 그 이벤트로 워밍하려면 회원 수만큼 워밍하거나 배치 완료를 알려 줄 상태를 새로 들여야 한다. `BatchService`에 메서드 하나를 더하는 쪽이 작다.
- 갱신을 `@CachePut` 메서드로 둔 이유. 캐시 이름과 키 형식이 `WeeklyPostingSummaryService` 한 클래스에만 있다. `BatchService`가 `CacheManager`로 직접 쓰면 키 형식을 두 곳에서 알아야 하고, 그 호출은 오류 처리기를 거치지 않는다. 삭제 전용 `evictWeeklyStatistics`는 워밍에만 쓰였으므로 지웠다.
- 직렬화기 빈. 역직렬화 허용 타입은 보안 결정이라 한 곳에 둔다. `CacheConfig`에 같은 검증기를 다시 만들면 두 목록이 따로 바뀔 수 있다.

## 기각한 대안

- **기본 캐시 오류 처리기.** Redis가 없으면 통계 API가 실패한다. 테스트에서 처리기를 `SimpleCacheErrorHandler`로 바꾸자 Redis 없이 API를 부르는 테스트가 실패했다.
- **수동 TTL 갱신 코드.** time-to-idle 설정 한 줄로 같은 동작을 얻는다.
- **배치 완료 시 모든 주 캐시 일괄 삭제.** 배치가 바꾼 주는 한 주인데 다른 주까지 캐시 미스를 만든다.
- **기본 비동기 쓰기 유지.** 위 근거대로 배치 반환 시점에 캐시가 준비되었다고 보장하지 못하고, 쓰기 오류가 처리기에 닿지 않는다.
- **`StatisticsUpdateEvent` 리스너에서 워밍.** 위 근거대로 배치 완료 신호가 아니다.
- **삭제 후 프록시 조회로 워밍(처음 구현).** 위 근거대로 삭제가 실패하면 옛 값의 TTL을 14일로 늘린다.
- **응답 DTO 전체를 캐시(처음 구현).** 위 근거대로 전체 회원 수가 캐시 수명 동안 고정된다.
- **회원이 바뀔 때 주간 통계 캐시를 무효화.** member 모듈이 posting의 캐시를 알아야 한다. 의존 방향(posting → category → member)을 거스른다.
- **세대 번호로 늦게 도착한 캐시 쓰기를 막기(PR #100 리뷰 F1).** 아래 한계의 경합을 막을 수 있지만, 키마다 세대 값을 따로 두고 쓰기 전에 비교하는 코드가 필요하다. 경합 창이 좁아 이 복잡도를 들이지 않는다.
- **`CacheConfig`에 허용 타입 검증기를 따로 생성.** 허용 목록이 두 곳에 생긴다.

## 결과와 한계

- 테스트. `StatisticsCacheIntegrationTest`(Testcontainers Redis)는 같은 주를 두 번 조회하면 포스팅 저장소가 한 번만 불리는지, 키 `statistics:weekly:2025-01-06`에 집계 값이 TTL 14일로 저장되는지, TTL을 1분으로 줄인 뒤 다시 조회하면 14일로 돌아오는지 확인한다. 같은 테스트는 회원 수가 1에서 2로 바뀌면 같은 주 재조회의 전체 회원 수가 2이고 포스팅 집계 조회는 한 번뿐인지도 확인한다. `WeeklyStatisticsWithoutRedisIntegrationTest`는 아무도 듣지 않는 포트를 Redis 주소로 주고 주간 통계 API가 200과 DB 값을 돌려주는지 확인한다. `WeeklyStatisticsCacheWarmingIntegrationTest`(MySQL, Redis 컨테이너)는 배치 전 캐시에 0건 값을 넣고 TTL을 1분으로 줄인 뒤 배치를 돌린다. 삭제 없이도 같은 키에 새 값(5건)이 있고 TTL이 14일인지, `StatisticsService.getWeeklyStatistics`의 반환값이 새 값인지 확인한다. `BatchServiceTest`는 수집 주의 `refreshSummary` 호출, 워밍 실패 시에도 `COMPLETED`, `FAILED`면 워밍하지 않음을 확인한다.
- 깨뜨려 보기. `enableTimeToIdle()`을 빼면 TTL 갱신 테스트가, 처리기를 `SimpleCacheErrorHandler`로 바꾸면 Redis 없음 테스트가, 워밍 호출을 빼면 워밍 통합 테스트가 실패했다. 즉시 쓰기를 켜기 전에는 워밍 통합 테스트가 실패했다. 워밍을 `refreshSummary` 대신 `getSummary`로 부르면(삭제가 실패한 상황과 같다) 워밍 통합 테스트가 옛 값 때문에 실패했다. 전체 회원 수를 고정값으로 바꾸면 회원 수 테스트가 실패했다.
- 전체 `./gradlew test`가 통과했다(291개, 실패 0, 스킵 1. 스킵은 기존 `MemberIntegrationTest`의 것이다).
- 워밍은 배치 시작일이 속한 한 주만 다시 채운다. 여러 주에 걸친 수동 배치는 나머지 주의 캐시를 그대로 둔다.
- time-to-idle 때문에 14일 안에 한 번이라도 조회되는 주는 캐시가 계속 살아 있다. 배치 완료 외의 경로로 포스팅이 바뀌면(예: 오류 재시도로 `PostingService.savePosting`이 다시 저장) 그 주의 캐시는 다음 배치 워밍 전까지 옛 값을 돌려준다.
- 회원 영구 삭제 후 캐시 미갱신은 #101에서 다룬다.
- 늦은 캐시 쓰기 경합(PR #100 리뷰 F1, 알려진 한계로 수용). 배치 워밍 직전에 캐시 미스로 시작한 조회가 옛 DB 값을 읽고, 워밍이 새 값을 쓴 뒤에 옛 값을 쓰면 캐시는 옛 집계를 갖는다. 경합 창은 그 조회 한 번의 DB 집계 시간이고, 워밍 순간에 같은 주를 조회해야 겹친다. 정기 배치는 한국 시간 월요일 00:00에 시작해 직전 주를 수집하므로 그 주를 그 순간 조회하는 사용자는 드물다고 본다(추정, 측정하지 않음). 겹치면 다음 배치는 다른 주를 수집하므로, time-to-idle로 조회가 이어지는 동안 옛 값이 남는다. 그 주를 수동 배치로 다시 돌리면 워밍이 덮어쓴다.
- 캐시 값 타입이 `WeeklyStatisticsResponse`에서 `WeeklyPostingSummary`로 바뀌었다. 키 형식은 같다. 이 PR의 첫 버전을 로컬에서 돌려 Redis에 옛 타입 값이 남아 있으면 조회가 형 변환 오류로 실패할 것이므로(추론, 확인 안 함) 그 키를 지워야 한다. 운영에는 아직 배포되지 않아 해당하지 않는다.
- Redis 장애 중에는 요청마다 조회와 저장 두 번 연결을 시도하고 WARN 로그 두 줄을 남긴다. 연결 거부는 바로 실패하지만, 패킷이 버려지는 장애에서는 Lettuce 연결 타임아웃만큼 응답이 늦어질 수 있다(측정하지 않은 추정).
- `GETEX`는 Redis 6.2 이상 명령이다. 로컬 docker-compose와 테스트는 `redis:7.4`를 쓴다. 운영 Redis도 6.2 이상이어야 한다. (2026-12-05 정정: 아래 PR #100 리뷰 F2 후속 절에서 time-to-idle을 껐다. 캐시 조회가 `GETEX`를 쓰지 않으므로 이 요구는 더 이상 없다.)
- 테스트 프로필(`src/test/resources/application-test.properties`)은 Redis 주소를 `localhost:1`로 둔다. 개발용 `localhost:6379`에 로컬 Redis가 떠 있어도 테스트가 그 Redis에 캐시를 쓰지 않는다(PR #100 리뷰 2회차 F3). Redis 컨테이너를 쓰는 테스트는 `@ServiceConnection`이 이 주소를 덮어쓴다. 컨테이너 없이 도는 기존 테스트(예: 배치를 실제로 돌리는 `PostingBatchIntegrationTest`)는 연결이 거부되고 캐시 오류 처리기가 WARN 로그만 남겨 DB 값으로 진행한다.

## 후속 (2026-12-04, #101)

- Issue: #101
- PR: #102
- Related: #67, PR #100 (리뷰 2회차 F1, 3회차 F1에서 넘어온 항목)
- 상태: 채택

### 맥락

이슈 #101은 오류 재시도(`retryError`)와 데드레터 재시도(`retryDeadLetter`)가 `PostingService.savePosting`으로 포스팅을 고쳐도 그 주의 캐시가 그대로라고 보고했다. 위 "결과와 한계"에도 같은 문장이 있다. PR #100 리뷰 2회차 F1은 회원 영구 삭제가 포스팅을 지워도 캐시가 그대로라는 점을, 3회차 F1은 배치가 `FAILED`로 끝나도 그 전에 저장한 포스팅은 커밋되어 있다는 점을 지적했다.

### 결정

1. 오류 재시도와 데드레터 재시도 경로는 바꾸지 않는다. 두 경로는 포스팅을 저장하지 않는다. `retryError`는 오류 행의 재시도 횟수만 올리고, `retryDeadLetter`는 데드레터 행만 지운다. 응답 문구는 "재시도 요청이 큐에 추가됨"이지만 큐에 넣는 코드는 없다. `PostingService.savePosting`을 부르는 곳은 배치의 `BatchTaskProcessor` 한 곳이다(코드 검색으로 확인). 그래서 이슈가 보고한 경로에서는 캐시가 옛 값이 되지 않는다. 배치 밖에서 포스팅을 바꾸는 경로는 회원 영구 삭제뿐이다.
2. 회원 영구 삭제. `PostingMemberDataPurgeAdapter`가 포스팅을 지우기 전에 그 회원 포스팅의 주 목록(`findDistinctWeekStartDatesByMemberId`)을 구한다. 트랜잭션이 커밋된 뒤(`TransactionSynchronization.afterCommit`) 각 주에 `WeeklyPostingSummaryService.refreshSummary`를 부른다. 한 주의 갱신이 실패하면 WARN 로그만 남기고 다음 주로 넘어간다. 영구 삭제 결과에는 영향이 없다.
3. 배치. `warmWeeklyStatistics` 호출을 `runBatch`의 `finally`로 옮겼다. 실행 기록을 만든 뒤에는 `COMPLETED`든 `FAILED`든 수집 주를 다시 계산해 덮어쓴다. 위 결정 7의 "`FAILED`로 끝나면 워밍하지 않는다"는 이 결정으로 바뀐다. 갱신 실패는 전과 같이 WARN 로그만 남기고 배치 결과와 반환값에 영향을 주지 않는다.

### 근거

- 커밋 후 갱신. 삭제 트랜잭션 안에서 갱신하면 같은 트랜잭션이 지운 결과를 읽어 캐시에 쓴다. 그 트랜잭션이 롤백되면 DB에는 포스팅이 남고 캐시만 지워진 값을 갖는다.
- 지우기 전에 주 목록을 구하는 이유. 지운 뒤에는 어느 주가 영향을 받았는지 알 수 없다.
- 어댑터 안에서 처리. member 모듈은 `MemberDataPurgePort`만 알고 주간 통계 캐시를 모른다. 의존 방향(posting → category → member)이 그대로다.
- `finally`에 둔 이유. 배치는 `COMPLETED`, 작업 예외, 상한 시간 초과, 호출 스레드 interrupt 네 가지로 끝난다. 실패 세 경로 모두 그 전에 커밋된 포스팅이 있을 수 있다. 각 경로에 호출을 넣으면 같은 줄이 네 곳에 생긴다.
- `refreshSummary` 재사용. 위 근거의 `@CachePut` 이유와 같다. 삭제에 기대지 않고 DB에서 다시 계산한 값으로 덮어쓴다.

### 기각한 대안

- **`savePosting` 안에서 캐시 갱신.** 배치는 회원마다 하루씩 저장하므로 한 번 실행에 회원 수 × 7번 재집계한다.
- **TTL 단축.** time-to-idle 때문에 조회가 이어지면 옛 값이 계속 남는다. 원인을 그대로 둔다.
- **캐시 삭제만 하기.** 오류 처리기가 삭제 오류를 삼키면 옛 값이 남는다. 삭제 직후 시작한 조회가 옛 DB 값을 다시 쓰는 경합도 남는다.
- **오류 재시도와 데드레터 재시도에서 `refreshSummary` 호출.** 메인 에이전트가 처음 정한 방향이다. 두 경로는 포스팅을 바꾸지 않으므로 다시 계산해도 같은 값이 나온다. 수정 전에 실패하는 테스트를 만들 수 없다.
- **재시도 경로가 실제로 다시 수집하도록 구현.** 이슈 범위 밖의 새 기능이다.
- **member 모듈에서 캐시 갱신.** 의존 방향을 거스른다.

### 결과와 한계

- 테스트. `MemberPurgeWeeklyStatisticsCacheIntegrationTest`(MySQL, Redis 컨테이너)는 캐시된 주에 포스팅이 있는 유일한 회원을 영구 삭제한 뒤 다시 조회하면 포스팅 합계와 활동 회원 수가 0인지 확인한다. `WeeklyStatisticsCacheWarmingIntegrationTest`의 새 테스트는 회원 둘 중 하나의 수집이 예외로 끝나 배치가 `FAILED`일 때, 미리 캐시된 0건 값 대신 DB에 반영된 값(5건, 활동 회원 1명)을 돌려주는지 확인한다. `PostingMemberDataPurgeAdapterTest`는 커밋 전에는 갱신하지 않고 커밋 후 주마다 갱신하는지, 한 주의 갱신이 실패해도 예외 없이 다음 주를 갱신하는지 확인한다. `BatchServiceTest`는 `FAILED`에서도 수집 주를 갱신하는지, 그 갱신이 실패해도 `FAILED`로 끝나고 예외가 없는지 확인한다.
- 수정 전 실패. 테스트만 먼저 커밋한 상태에서 영구 삭제 통합 테스트, `FAILED` 배치 통합 테스트, `BatchServiceTest`의 `FAILED` 갱신 테스트가 실패했다.
- 영구 삭제 통합 테스트는 갱신을 커밋 전에 해도 통과한다(같은 트랜잭션이 삭제 결과를 읽는다). 커밋 후라는 순서는 어댑터 단위 테스트가 지킨다.
- 전체 `./gradlew clean test`가 통과했다(296개, 실패 0, 스킵 1. 스킵은 기존 `MemberIntegrationTest`의 것이다).
- 커밋 후 갱신은 영구 삭제 요청 스레드에서 동기로 돈다. 회원 포스팅이 있던 주의 수만큼 집계 쿼리가 돌아 응답이 그만큼 늦어진다(측정하지 않음).
- `afterCommit`에서 부른 `refreshSummary`는 이미 커밋된 트랜잭션의 자원에 참여한다. Spring 문서는 이 시점의 트랜잭션 작업에 `REQUIRES_NEW`를 권한다. 읽기 전용 조회라 통합 테스트에서 커밋된 값을 읽었다.
- 호출 스레드 interrupt로 끝난 배치는 interrupt 상태를 되돌린 뒤 갱신한다. 이 상태에서 DB나 Redis 호출이 실패할 수 있다(추정, 확인하지 않음). 실패하면 WARN 로그만 남고 캐시는 옛 값을 가진다.
- 상한 시간 초과 뒤 작업 스레드가 종료 유예(30초) 안에 멈추지 않으면 갱신 뒤에 저장이 더 커밋될 수 있다. 그 저장은 다음 갱신 전까지 캐시에 반영되지 않는다.
- 여러 주에 걸친 수동 배치는 여전히 시작일이 속한 주만 다시 계산한다.
- 동시 영구 삭제 경합(PR #102 리뷰 F1, 알려진 한계로 수용). 같은 주에 포스팅한 회원 A와 B를 동시에 영구 삭제하면, A의 커밋 후 갱신이 아직 지워지지 않은 B의 포스팅을 읽고 B의 갱신이 0건을 쓴 뒤에 그 값을 쓸 수 있다. 그러면 캐시는 이미 지운 B의 집계를 갖는다. 위 "결과와 한계"의 늦은 캐시 쓰기 경합과 같은 종류다. 영구 삭제의 잠금은 회원별이라 막지 못한다. 서로 다른 회원의 영구 삭제가 같은 주에 대해 이 짧은 창 안에 겹치는 일은 드물다고 본다(추정, 측정하지 않음). 겹쳐도 캐시 TTL이 저장 시점부터 고정 14일이라 옛 값은 최대 14일 뒤 사라진다.

## 후속 (2026-12-05, PR #100 리뷰 F2)

- Issue: #101
- PR: #102
- Related: #67, PR #100 (리뷰 3회차 F2)
- 상태: 채택

### 맥락

위 결정 3은 캐시 설정에 `enableTimeToIdle()`을 켜서 조회할 때마다 남은 TTL을 14일로 되돌렸다. 이슈 #67 원안도 조회 시 TTL 연장이었다. PR #100 리뷰 3회차 F2는 캐시 갱신이 한 번 실패하면 남은 옛 값이 조회될 때마다 14일씩 연장되어 사실상 영원히 남을 수 있다고 지적했다. 갱신 실패는 오류 처리기가 WARN 로그만 남기고 삼키므로 다시 바로잡는 경로가 없다.

### 결정

1. `CacheConfig`에서 `enableTimeToIdle()`을 뺀다. TTL은 저장 시점부터 고정 14일이다. 조회는 TTL을 바꾸지 않는다. 위 결정 3의 time-to-idle은 이 결정으로 바뀐다.
2. 이슈 #67 원안(조회 시 TTL 연장)과 다르다. 사용자가 2026-12-05에 정했다.

### 근거

- 고정 TTL이면 갱신이 실패해 남은 옛 값도 저장 후 최대 14일 뒤 사라지고, 다음 조회가 DB에서 새로 읽어 다시 캐시한다. 옛 값의 수명에 상한이 생긴다.
- 자주 조회되는 주도 14일마다 한 번 DB 집계를 다시 한다. 집계 한 번의 비용으로 옛 값의 수명을 묶는다.
- 캐시 조회가 `GETEX` 대신 `GET`을 쓰므로 위 "결과와 한계"의 Redis 6.2 요구가 사라진다.

### 기각한 대안

- **조회 시 연장 유지(이슈 #67 원안).** 갱신이 한 번 실패하면 조회가 이어지는 동안 옛 값이 무기한 남는다.
- **조회 시 연장 + 최대 수명.** 옛 값의 수명에 상한을 두면서 자주 조회되는 주의 히트율도 지키지만, 키마다 최초 저장 시각을 따로 두고 조회 때 비교해 TTL을 다시 계산하는 코드가 필요하다. 구현이 복잡하다.

### 결과와 한계

- 테스트. `StatisticsCacheIntegrationTest`의 TTL 갱신 테스트를 "캐시에서 조회해도 남은 TTL은 늘어나지 않는다"로 바꿨다. 집계를 캐시한 뒤 TTL을 1분으로 줄이고 다시 조회하면 TTL이 1분 이하로 남고 포스팅 집계 조회는 한 번뿐인지 확인한다.
- 수정 전 실패. 테스트만 바꾸고 `enableTimeToIdle()`이 남은 상태에서 이 테스트가 실패했다.
- 위 "깨뜨려 보기"의 `enableTimeToIdle()` 문장, "결과와 한계"의 "14일 안에 한 번이라도 조회되는 주는 캐시가 계속 살아 있다"와 늦은 쓰기 경합의 "time-to-idle로 조회가 이어지는 동안 옛 값이 남는다"는 이 결정 전의 동작이다. 이제 옛 값은 저장 후 최대 14일 남는다.
- 전체 `./gradlew clean test`가 통과했다(296개, 실패 0, 스킵 1. 스킵은 기존 `MemberIntegrationTest`의 것이다).
- 자주 조회되는 주도 14일마다 캐시 미스가 한 번 생긴다.
