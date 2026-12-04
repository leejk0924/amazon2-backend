# 0008. Redis 인프라는 선택 의존으로 도입한다

- Issue: #66
- PR: #TBD
- Related: #56 (Docker HEALTHCHECK), #67 (통계 캐싱), #68 (Rate Limiter 저장소 선택)
- 상태: 채택

## 맥락

통계 캐싱(#67)과 Redis 기반 Rate Limiter(#68)가 Redis를 쓴다. 이 이슈는 그 앞단으로 의존성, 연결 설정, `RedisTemplate` 빈, 로컬 docker-compose 서비스를 준비한다. 아직 Redis를 읽거나 쓰는 기능 코드는 없다.

지금 로컬, 테스트, 운영 환경 어디에도 Redis 서버가 있다고 가정할 수 없다. 운영 컨테이너는 `/actuator/health`로 HEALTHCHECK를 한다(#56). Spring Boot는 Redis 스타터가 있으면 Redis 헬스 인디케이터를 켜고, Redis에 닿지 못하면 전체 헬스를 DOWN으로 만든다.

## 결정

1. 의존성. `spring-boot-starter-data-redis`를 추가한다. 테스트에는 `spring-boot-starter-data-redis-test`(`@DataRedisTest`)와 `com.redis:testcontainers-redis`를 추가한다. 둘 다 Spring Boot 4.0.0 BOM이 버전을 관리한다.
2. 연결 정보. `application.yml`은 `spring.data.redis.host: ${REDIS_HOST:localhost}`, `port: ${REDIS_PORT:6379}`로 환경 변수를 읽고 로컬 기본값을 둔다. `application-prod.yml`은 `host: ${REDIS_HOST}`와 `password: ${REDIS_PASSWORD:}`만 둔다. 포트는 기본 파일의 `${REDIS_PORT:6379}`를 그대로 쓴다. 비밀값은 커밋하지 않는다.
3. 헬스 체크. `management.health.redis.enabled: false`로 Redis 헬스 인디케이터를 끈다. Redis가 없어도 `/actuator/health`는 UP이다.
4. `batch.rate-limiter.type` 프로퍼티를 `in-memory`(값: `in-memory` | `redis`)로 추가한다. 이 값을 읽는 코드는 #68에서 만든다. 지금은 `BatchProperties`(`batch` 접두사)에 필드가 없어 바인딩에서 무시된다.
5. `RedisConfig`는 `RedisTemplate<String, Object>` 빈을 `redisTemplate`이라는 이름으로 등록한다. 키와 해시 키는 `RedisSerializer.string()`, 값과 해시 값은 `GenericJacksonJsonRedisSerializer`로 직렬화한다. 빈 이름이 같아서 Spring Boot의 기본 `RedisTemplate<Object, Object>`는 만들어지지 않는다.
6. 이슈가 적은 `GenericJackson2JsonRedisSerializer` 대신 `GenericJacksonJsonRedisSerializer`를 쓴다. 기본 타입 정보(`@class`)는 `BasicPolymorphicTypeValidator`로 `com.jk.amazon2.`와 `java.` 하위 타입만 허용한다.
7. 로컬 docker-compose에 `redis:7.4` 서비스(`amazon-redis`, 6379 포트)를 추가한다. 통합 테스트도 같은 이미지를 쓴다.

## 근거

- Spring Data Redis 4.0에서 `GenericJackson2JsonRedisSerializer`는 `@Deprecated(since = "4.0", forRemoval = true)`다(jar의 바이트코드로 확인). Jackson 3(`tools.jackson`)용 후속 클래스가 `GenericJacksonJsonRedisSerializer`다. Spring Boot 4 웹 스타터가 이미 Jackson 3을 가져오므로 새 의존이 늘지 않는다.
- 옛 직렬화기의 기본 생성자는 모든 하위 타입을 허용하는 기본 타이핑을 켰다. 4.0은 같은 동작을 `enableUnsafeDefaultTyping()`이라는 이름으로 남겼다. Redis 값을 역직렬화할 때 임의 클래스를 만들 수 있으면 역직렬화 공격 면이 된다. 저장할 값은 이 프로젝트의 DTO와 JDK 컬렉션, 날짜 타입이면 충분하므로 그 두 패키지만 허용한다.
- Lettuce는 첫 명령을 보낼 때 연결한다. 그래서 Redis가 없어도 애플리케이션 컨텍스트는 뜬다. 남는 실패 지점은 헬스 인디케이터 하나였다. 인디케이터를 끄는 설정 한 줄이 가장 작은 방법이다.
- 운영 파일에 `port: ${REDIS_PORT}`를 두면, 환경 변수가 없는 기존 배포에서 `${REDIS_PORT}` 문자열을 int로 바꾸지 못해 기동이 실패한다(test+prod 프로필 임시 테스트로 재현, `NumberFormatException`). 그래서 포트는 운영 파일에서 뺐다. 호스트와 비밀번호는 문자열이라 값이 없어도 기동은 성공한다.

## 기각한 대안

- **Redis를 필수 의존으로 만들고 없으면 기동 실패.** 로컬, 기존 테스트, 기존 배포가 모두 Redis 서버를 새로 요구하게 된다. 지금 Redis를 쓰는 기능이 없으니 얻는 것이 없다.
- **Redis 헬스를 `readiness` 같은 별도 헬스 그룹으로 분리.** 그룹 설정과 HEALTHCHECK 경로 변경이 함께 필요하다. Redis를 실제로 쓰는 #67, #68 이후에 정할 일이다.
- **`GenericJackson2JsonRedisSerializer` 그대로 사용.** 제거 예정 API이고 Jackson 2 `ObjectMapper`가 필요하다. 메인 코드가 Jackson 2를 직접 쓰지 않는다.
- **`enableUnsafeDefaultTyping()`.** 옛 기본 동작과 같지만 허용 범위가 모든 클래스다. 위 근거로 기각했다.
- **운영 파일에 `port: ${REDIS_PORT}`.** 위 근거대로 기존 배포의 기동을 깬다.
- **testcontainers-junit-jupiter의 `@Container`.** 프로젝트에 그 의존성이 없다. 기존 `TestContainerConfig`처럼 `@TestConfiguration`의 `@ServiceConnection` 빈으로 컨테이너를 띄운다.

## 결과와 한계

- 테스트: `RedisConfigIntegrationTest`가 Testcontainers Redis에 record(문자열, long, `LocalDate`, `List`)를 저장하고 다시 읽어 같은 타입과 값인지 확인한다. `ActuatorHealthIntegrationTest`는 Redis 서버 없이 `/actuator/health`가 200, UP인지 확인한다. 이 테스트에 `management.health.redis.enabled=true`를 임시로 주면 실패했다. 설정이 실제로 효과가 있다는 뜻이다.
- 전체 `./gradlew clean test`가 Redis 서버 없이 통과했다(282개, 실패 0, 스킵 1. 스킵은 기존 `MemberIntegrationTest`의 것이다).
- 운영에서 `REDIS_HOST`가 없으면 호스트가 `${REDIS_HOST}` 문자열로 남는다. 기동은 성공하고, Redis를 처음 쓰는 순간 연결 오류가 난다. #67, #68이 Redis를 쓰기 시작하면 운영 환경 변수를 먼저 넣어야 한다.
- Redis 헬스 인디케이터가 꺼져 있어 Redis 장애가 헬스 체크에 보이지 않는다. Redis를 필수로 쓰게 되면 다시 켤지 정해야 한다.
- 허용하지 않은 패키지의 타입(예: Spring Data의 `PageImpl`)을 값으로 넣으면 역직렬화가 실패한다. 캐싱할 때는 프로젝트 DTO로 바꿔 넣어야 한다.
- JPA와 Redis 스타터가 함께 있어 Spring Data가 저장소 인터페이스마다 Redis 저장소 후보가 아니라는 INFO 로그를 남긴다. 동작에는 영향이 없다.
