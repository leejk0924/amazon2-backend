# 0009. 주간 통계는 Redis에 캐시하고 배치 완료 시 수집 주를 다시 채운다

- Issue: #67
- PR: #100
- Related: #66, PR #99 (ADR 0008 Redis 선택 의존)
- 상태: 채택

## 맥락

주간 통계 API(`GET /api/postings/weekly-statistics`)는 요청마다 회원 수와 그 주의 포스팅 전체를 DB에서 읽어 합계를 낸다. 주간 데이터는 매주 배치가 채운 뒤 거의 바뀌지 않으므로 같은 주를 반복 조회하면 같은 쿼리를 되풀이한다.

ADR 0008은 Redis를 선택 의존으로 들였다. Redis 서버가 없어도 애플리케이션이 떠야 하고, `RedisTemplate`의 값 역직렬화는 `com.jk.amazon2.`와 `java.` 하위 타입만 허용한다.

## 결정

1. `StatisticsService.getWeeklyStatistics(weekStartDate)`에 `@Cacheable(cacheNames = "statistics:weekly", key = "#weekStartDate.toString()")`을 붙인다. 캐시 접두사는 `캐시 이름 + ":"`이라 Redis 키는 `statistics:weekly:2025-01-06` 형식이다. 캐시 값은 프로젝트 DTO인 `WeeklyStatisticsResponse` record다.
2. 새 `CacheConfig`가 `@EnableCaching`과 `RedisCacheManager` 빈을 둔다. 기본 캐시 설정은 TTL 14일, `enableTimeToIdle()`, 위 접두사, 값 직렬화기다.
3. 캐시 쓰기는 `RedisCacheWriter.create(connectionFactory, writer -> writer.immediateWrites())`로 즉시 쓰기를 켠다.
4. `CacheConfig`는 `CachingConfigurer.errorHandler()`로 Spring의 `LoggingCacheErrorHandler`를 돌려준다. 캐시 조회, 저장, 삭제 오류는 WARN 로그만 남기고, 조회 오류는 캐시 미스로 처리되어 원래 메서드(DB 조회)가 실행된다.
5. 값 직렬화기는 `RedisConfig`의 `redisValueSerializer` 빈 하나로 모은다. `RedisTemplate`과 `RedisCacheManager`가 같은 빈을 주입받는다. 허용 타입 목록은 ADR 0008 그대로다.
6. 캐시 워밍. `BatchService`가 실행을 `COMPLETED`로 저장한 직후, 배치 시작일이 속한 주의 월요일(`previousOrSame(MONDAY)`)을 구한다. 그 주에 대해 `StatisticsService.evictWeeklyStatistics`(`@CacheEvict`)를 부른 뒤 `getWeeklyStatistics`를 부른다. 둘 다 주입된 프록시를 거치므로 캐시가 새 값으로 채워진다. `FAILED`로 끝나면 워밍하지 않는다. 워밍 중 예외는 WARN 로그만 남기고 배치 결과와 반환값에 영향을 주지 않는다.

## 근거

- time-to-idle. 프로젝트의 Spring Data Redis 4.0.0 jar에 `RedisCacheConfiguration.enableTimeToIdle()`이 있다(javap로 확인). 켜면 캐시 조회가 만료 시간을 다시 설정하는 `GETEX`로 읽어서, 조회할 때마다 남은 TTL이 14일로 돌아간다. 수동으로 TTL을 갱신하는 코드가 필요 없다.
- 즉시 쓰기. Spring Data Redis 4.0의 `DefaultRedisCacheWriter`는 비동기 조회를 지원하는 드라이버(Lettuce)에서 기본으로 `put`과 `evict`를 비동기로 보낸다(`immediateWrites` 기본값 false, 소스로 확인). 처음 구현에서 통합 테스트가 `@Cacheable` 호출 직후 Redis 키를 읽었을 때 값이 없었고, 배치가 끝난 직후에도 값이 없었다. 이슈의 목표는 "사용자 조회 전에 캐시가 준비된 상태 보장"이다. 즉시 쓰기를 켜면 배치가 반환될 때 캐시가 이미 채워져 있다. 비동기 쓰기의 실패는 `CompletableFuture` 안에서 끝나 오류 처리기에 닿지 않는데, 즉시 쓰기는 쓰기 오류도 오류 처리기로 보낸다.
- 오류 처리기. Redis가 선택 의존이므로 Redis가 없거나 장애일 때 통계 API가 실패하면 안 된다. Spring 기본 처리기(`SimpleCacheErrorHandler`)는 캐시 예외를 그대로 던진다. `LoggingCacheErrorHandler`는 Spring이 제공하는 "로그만 남기고 진행" 구현이라 새 클래스를 만들 필요가 없다.
- 키를 `#weekStartDate.toString()`으로 둔 이유. 키 형식을 캐시의 변환 서비스 설정에 맡기지 않고 `LocalDate`의 ISO 문자열(`2025-01-06`)로 고정한다. 이슈가 정한 키 형식이 그대로 Redis에 남는지 테스트가 확인한다.
- 워밍 위치. 배치 완료를 아는 곳은 `BatchService.runBatch`의 `completeExecution` 직후 한 곳이다. `StatisticsUpdateEvent`는 회원 한 명의 한 주 포스팅이 저장될 때마다 발행되는 월별 집계용 이벤트라 배치 완료 신호가 아니다. 그 이벤트로 워밍하려면 회원 수만큼 워밍하거나 배치 완료를 알려 줄 상태를 새로 들여야 한다. `BatchService`에 메서드 하나를 더하는 쪽이 작다.
- 삭제를 `@CacheEvict` 메서드로 둔 이유. 캐시 이름과 키 형식이 `StatisticsService` 한 클래스에만 있다. `BatchService`가 `CacheManager`로 직접 지우면 키 형식을 두 곳에서 알아야 하고, 그 호출은 오류 처리기를 거치지 않는다.
- 직렬화기 빈. 역직렬화 허용 타입은 보안 결정이라 한 곳에 둔다. `CacheConfig`에 같은 검증기를 다시 만들면 두 목록이 따로 바뀔 수 있다.

## 기각한 대안

- **기본 캐시 오류 처리기.** Redis가 없으면 통계 API가 실패한다. 테스트에서 처리기를 `SimpleCacheErrorHandler`로 바꾸자 Redis 없이 API를 부르는 테스트가 실패했다.
- **수동 TTL 갱신 코드.** time-to-idle 설정 한 줄로 같은 동작을 얻는다.
- **배치 완료 시 모든 주 캐시 일괄 삭제.** 배치가 바꾼 주는 한 주인데 다른 주까지 캐시 미스를 만든다.
- **기본 비동기 쓰기 유지.** 위 근거대로 배치 반환 시점에 캐시가 준비되었다고 보장하지 못하고, 쓰기 오류가 처리기에 닿지 않는다.
- **`StatisticsUpdateEvent` 리스너에서 워밍.** 위 근거대로 배치 완료 신호가 아니다.
- **`@CachePut` 갱신 메서드 하나로 덮어쓰기.** 삭제와 조회 사이의 짧은 미스 구간이 없어진다는 장점이 있다. 이슈와 메인 에이전트 결정이 "삭제 후 프록시 조회"를 정했고, 사용자가 보는 결과(배치 후 새 값이 캐시에 있음)는 같아서 결정대로 구현했다.
- **`CacheConfig`에 허용 타입 검증기를 따로 생성.** 허용 목록이 두 곳에 생긴다.

## 결과와 한계

- 테스트. `StatisticsCacheIntegrationTest`(Testcontainers Redis)는 같은 주를 두 번 조회하면 저장소가 한 번만 불리는지, 키 `statistics:weekly:2025-01-06`에 TTL 14일로 저장되는지, TTL을 1분으로 줄인 뒤 다시 조회하면 14일로 돌아오는지 확인한다. `WeeklyStatisticsWithoutRedisIntegrationTest`는 아무도 듣지 않는 포트를 Redis 주소로 주고 주간 통계 API가 200과 DB 값을 돌려주는지 확인한다. `WeeklyStatisticsCacheWarmingIntegrationTest`(MySQL, Redis 컨테이너)는 배치 전 캐시에 0건 값을 넣고, 배치가 끝난 뒤 같은 키에 새 값(5건)이 있는지 확인한다. `BatchServiceTest`는 삭제 후 조회 순서, 워밍 실패 시에도 `COMPLETED`, `FAILED`면 워밍하지 않음을 확인한다.
- 깨뜨려 보기. `enableTimeToIdle()`을 빼면 TTL 갱신 테스트가, 처리기를 `SimpleCacheErrorHandler`로 바꾸면 Redis 없음 테스트가, 워밍 호출을 빼면 워밍 통합 테스트가 실패했다. 즉시 쓰기를 켜기 전에는 워밍 통합 테스트가 실패했다.
- 전체 `./gradlew clean test`가 통과했다(290개, 실패 0, 스킵 1. 스킵은 기존 `MemberIntegrationTest`의 것이다).
- 워밍은 배치 시작일이 속한 한 주만 다시 채운다. 여러 주에 걸친 수동 배치는 나머지 주의 캐시를 그대로 둔다.
- time-to-idle 때문에 14일 안에 한 번이라도 조회되는 주는 캐시가 계속 살아 있다. 배치 완료 외의 경로로 포스팅이 바뀌면(예: 오류 재시도로 `PostingService.savePosting`이 다시 저장) 그 주의 캐시는 다음 배치 워밍 전까지 옛 값을 돌려준다.
- 삭제와 조회 사이에 사용자 요청이 들어오면 그 요청이 DB를 한 번 더 조회한다. 결과는 같은 값이다.
- Redis 장애 중에는 요청마다 조회와 저장 두 번 연결을 시도하고 WARN 로그 두 줄을 남긴다. 연결 거부는 바로 실패하지만, 패킷이 버려지는 장애에서는 Lettuce 연결 타임아웃만큼 응답이 늦어질 수 있다(측정하지 않은 추정).
- `GETEX`는 Redis 6.2 이상 명령이다. 로컬 docker-compose와 테스트는 `redis:7.4`를 쓴다. 운영 Redis도 6.2 이상이어야 한다.
- Redis 컨테이너를 쓰지 않는 기존 통합 테스트는 `localhost:6379`를 바라본다. 개발자 PC에서 로컬 Redis가 떠 있으면 그 테스트들이 주간 통계를 조회할 때 로컬 Redis에 캐시를 쓴다. 지금은 그런 기존 테스트가 없다.
