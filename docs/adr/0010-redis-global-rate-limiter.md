# 0010. Redis 전역 Rate Limiter를 선택 구현으로 추가한다

- Issue: #68
- PR: #104
- Related: #66, PR #99 (Redis 인프라, ADR 0008), #80 (배치 취소와 interrupt), #91 (최대 실행 시간 경계)
- 상태: 채택

## 맥락

배치는 네이버 블로그를 크롤링한다. 요청 사이 간격은 `RateLimiter`가 지킨다. 이 클래스는 JVM 메모리에 다음 허용 시각을 들고 있다. 그래서 애플리케이션 인스턴스가 둘이면 간격도 둘로 나뉜다. JVM을 다시 시작하면 직전 요청 시각을 잊는다.

#66(PR #99)은 Redis 연결과 `batch.rate-limiter.type` 프로퍼티(기본 `in-memory`)를 준비했다. 이 프로퍼티를 읽는 코드는 없었다.

이슈 #68과 Notion 설계는 회원 단위 키(`rate-limiter:{memberId}`)와 `boolean tryAcquire(String memberId)`를 제안했다. 지금 배치는 회원을 한 명씩 차례로 처리한다. 회원 단위 키를 쓰면 회원이 바뀔 때마다 대기가 사라진다. 그러면 네이버 전체로 가는 요청 간격 보호가 없어진다.

## 결정

1. 포트. `RateLimiterPort` 인터페이스에 `void acquire()` 하나를 둔다. 간격이 찰 때까지 기다린 뒤 돌아온다. 대기 중 interrupt되면 interrupt 상태를 되돌리고 `RuntimeException`을 던진다. 기존 `RateLimiter`와 같은 계약이다. `BatchService.processQueue`의 호출부는 타입만 바뀐다.
2. 인메모리 구현. 기존 `RateLimiter`를 `InMemoryRateLimiter`로 이름만 바꾸고 포트를 구현한다. 동작은 바꾸지 않는다.
3. Redis 구현. `RedisRateLimiter`는 `StringRedisTemplate`으로 Lua 스크립트 하나를 실행한다. 스크립트는 한 번에 원자적으로 다음을 한다.
   - `TIME`으로 Redis 서버 시각을 밀리초로 구한다.
   - `ZREMRANGEBYSCORE`로 간격(윈도우)보다 오래된 기록을 지운다.
   - `ZCARD`가 0이면 `ZADD`로 지금 시각을 기록하고 `PEXPIRE`로 키 수명을 간격으로 둔 뒤 0을 돌려준다.
   - 0이 아니면 남은 기록이 윈도우를 벗어날 때까지 남은 밀리초를 돌려준다.
   Java 쪽은 0을 받을 때까지 돌려받은 시간만큼 `Thread.sleep`하고 다시 실행한다.
4. 키 단위. **이슈(및 Notion 설계)와 다르다.** 회원 단위 키 대신 키 하나 `rate-limiter:global`을 쓴다. 지금처럼 네이버로 가는 모든 요청 사이에 간격을 둔다. 사용자가 2026-12-05에 정했다.
5. 빈 선택. `BatchConfiguration`이 두 빈 메서드를 둔다. `batch.rate-limiter.type=in-memory`이거나 값이 없으면 `InMemoryRateLimiter`, `redis`이면 `RedisRateLimiter`를 만든다(`@ConditionalOnProperty`, 인메모리 쪽은 `matchIfMissing = true`). 간격은 지금과 같은 2초다.
6. Redis 장애. 스크립트 실행 예외를 잡지 않고 그대로 올린다. 장애 중에도 제한 없이 통과시키지 않는다(fail-open 아님).

## 근거

- 키 단위. 배치는 한 스레드가 큐에서 회원별 작업을 차례로 꺼낸다. 회원 단위 키에서는 다음 작업의 회원이 다르면 대기 없이 바로 요청한다. 네이버 입장에서는 간격 제한이 사라진다. 이 제한의 목적은 네이버 전체에 대한 요청 속도다.
- 블로킹 `acquire()`. #80과 #91은 `acquire()`가 기다리는 동안 interrupt로 풀리고, 돌아온 뒤 취소 여부를 다시 확인하는 흐름을 테스트로 고정했다. 메서드 모양을 유지하면 이 흐름과 테스트가 그대로 남는다.
- Redis 서버 시각. 인스턴스마다 시계가 조금씩 다를 수 있다. 클라이언트 시각을 넘기면 시계가 늦은 인스턴스가 간격을 짧게 본다. 스크립트 안에서 `TIME`을 쓰면 모든 인스턴스가 같은 시계를 쓴다. Redis 7은 스크립트를 효과 단위로 복제하므로 `TIME` 뒤에 쓰기 명령을 써도 된다.
- 지우기, 세기, 더하기 순서. 이슈는 `ZADD`를 먼저 적었다. 먼저 더하면 거절된 시도도 윈도우에 남아 다음 허용을 미룬다. 지우고 센 뒤 허용할 때만 더한다.
- `StringRedisTemplate`. `RedisConfig`의 `RedisTemplate<String, Object>`는 값을 JSON으로 직렬화한다. 스크립트 인자(간격 밀리초)도 JSON으로 바뀐다. `StringRedisTemplate`은 Spring Boot 자동 설정이 이미 만들고, 인자와 결과를 문자열로 다룬다.
- Redis 장애 시 예외 전파. 지금 구조에서 `acquire()`의 예외는 `processQueue` 밖으로 나가 `ExecutionException` 경로를 탄다. 배치는 FAILED로 끝나고 남은 작업은 처리하지 않는다. 다음 정기 실행이나 수동 실행이 다시 수집한다. 네이버 보호를 잃는 것보다 배치 한 번을 잃는 쪽이 낫다.

## 기각한 대안

- **이슈 설계대로 회원 단위 키(`rate-limiter:{memberId}`).** 위 근거대로 네이버 전체에 대한 간격 보호를 잃는다.
- **`boolean tryAcquire(...)`로 바꾸고 기다림은 호출부에 둔다.** `BatchService`가 재시도 루프와 sleep, interrupt 처리를 새로 가져야 한다. #80, #91이 고정한 취소 흐름을 다시 짜야 한다.
- **Redis 장애 시 제한 없이 통과(fail-open).** 장애 동안 네이버로 간격 없는 요청이 나간다.
- **Redis 장애를 작업 단위 재시도(`ErrorHandler`, 재큐잉)로 보낸다.** 지금 재시도 경로는 스크래퍼의 실패 결과만 받는다. 예외용 경로를 새로 만들어야 한다. 장애 중에는 대기 없이 같은 예외가 반복되므로 모든 작업이 몇 초 안에 재시도 3회를 넘겨 Dead Letter로 쌓인다.
- **클라이언트 시각을 스크립트 인자로 넘긴다.** 인스턴스 시계 차이만큼 간격이 줄어든다.
- **`@ConditionalOnProperty`를 구현 클래스에 붙이고 `@Component`로 등록한다.** 두 구현은 간격 값을 생성자로 받는다. 지금도 `BatchConfiguration`이 빈을 만든다. 조건을 빈 메서드에 붙여도 선택 결과는 같고, 구현 클래스는 `new`로 바로 테스트할 수 있다.
- **Bucket4j, Redisson 같은 라이브러리.** 새 의존성이 늘어난다. 필요한 것은 스크립트 하나다.
- **실제 HTTP 전송 경계에서 간격을 강제한다.** 전송 시각 기준으로 2초를 지킬 수 있다. 대신 스크래퍼가 전송 직전에 허가를 받거나 전송 시각을 다시 기록하도록 구조를 바꿔야 한다. 이번 이슈의 범위 밖이다.

## 결과와 한계

- 테스트
  - `InMemoryRateLimiterTest`: 기존 두 테스트를 옮기고 AssertJ로 바꿨다. 대기 중 interrupt 테스트를 더했다.
  - `RedisRateLimiterIntegrationTest`(Testcontainers `redis:7.4`): 연속 호출 사이 최소 간격, 두 인스턴스가 두 스레드에서 동시에 요청해도 모든 허용 사이에 간격이 있는지, 제한기의 sleep에 들어간 것을 스택으로 확인한 뒤 interrupt하면 `InterruptedException`을 원인으로 한 예외와 함께 대기가 풀리는지, Redis에 닿지 못할 때 `DataAccessException`이 호출자에게 가는지 확인한다. 스크립트가 늘 허용하도록, 인스턴스마다 키를 다르게, 연결 예외를 삼키도록, interrupt 뒤 예외 없이 돌아오도록 각각 바꾸면 해당 테스트가 실패했다.
  - `BatchConfigurationTest`: 프로퍼티가 없을 때, `in-memory`, `redis`일 때 고르는 빈을 확인한다.
  - `BatchServiceTest`: 속도 제한기가 예외를 던지면 작업을 처리하지 않고 FAILED로 끝나는지 확인한다.
  - 전체 `./gradlew clean test`: 305개, 실패 0, 스킵 1(기존 `MemberIntegrationTest`).
  - 일회성 확인(커밋하지 않음): 전체 애플리케이션 컨텍스트에 `batch.rate-limiter.type=redis`를 주면 `BatchService`가 `RedisRateLimiter`를 받고, 두 번 연속 호출에 2,026ms가 걸렸다.
- 운영에서 `redis`를 켜면 Redis 장애가 곧 배치 실패다. 첫 `acquire()`에서 예외가 나 배치가 FAILED로 끝난다.
- Lettuce 기본 명령 타임아웃은 60초다(`spring.data.redis.timeout` 미설정, 추론). Redis가 연결을 거절하지 않고 응답만 멈추면 `acquire()` 한 번이 그만큼 걸릴 수 있다. 배치 최대 실행 시간(#91)이 상한이다.
- 보장하는 것은 제한기가 허가를 기록한 시각 사이의 최소 2초다. 기준 시계는 `InMemoryRateLimiter`가 JVM 시계, `RedisRateLimiter`가 Redis `TIME`이다.
- `acquire()` 반환 시각과 실제 HTTP 전송 시각의 간격은 이보다 짧을 수 있다.
  - Redis 응답 지연. 스크립트가 허가를 기록한 뒤 응답이 호출자에게 닿는 시간이 호출마다 다르면 반환 간격이 줄어든다. 예를 들어 첫 응답만 1.5초 늦으면 Redis가 2초 간격으로 허가해도 반환 간격은 약 0.5초다(코드 경로에서 추론, 재현하지 않음).
  - 허가 뒤 전송 전 지연. 허가를 받은 워커가 HTTP 전송 직전에 멈추면, 그 전송과 다음 허가 뒤의 전송이 2초보다 가깝게 나갈 수 있다(코드 경로에서 추론, 재현하지 않음).
  - 이 특성은 단일 인스턴스에서도 생긴다. 기존 `InMemoryRateLimiter`도 허가 시각만 기록하므로 같다.
- 대기는 공정하지 않다. 여러 인스턴스가 함께 기다리면 먼저 깨어 스크립트를 실행한 쪽이 허용을 받는다. 진 쪽은 다시 기다린다. 간격은 지켜지지만 순서는 보장하지 않는다.
- 배치 단일 실행 보호(#81)는 JVM 안에서만 동작한다. 인스턴스 두 곳에서 배치가 동시에 돌면 두 배치가 같은 간격을 나눠 쓴다. 네이버로 가는 속도는 그대로이고 각 배치가 두 배 오래 걸린다.
- `batch.rate-limiter.type`에 두 값 말고 다른 값을 넣으면 `RateLimiterPort` 빈이 없어 기동이 실패한다(조건 정의에서 추론, 실행해 보지 않음).
- 키 `rate-limiter:global`은 마지막 허용 뒤 간격(2초)이 지나면 사라진다.
