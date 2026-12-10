# Mini Redis 아키텍처 및 단계별 구현 가이드

이 문서는 Mini Redis 프로젝트를 처음부터 단계별로 구현하면서 어떤 기술을 활용했고 왜 그렇게 설계했는지 기록한 기술 문서입니다.

---

## 1. Gradle Kotlin DSL 멀티 모듈 구조 설계 (Phase 1)

### 무엇을 구현했는가
하나의 루트 프로젝트(`mini-redis`) 아래에 직접 만드는 서버 모듈(`redis-server`)과 이를 사용하는 스프링 클라이언트 모듈(`spring-app`)을 분리하고 TCP 6379 포트 통신 기반을 구축했습니다.

### 어떻게 구현했는가
* 루트 `build.gradle.kts`의 `subprojects` 블록을 활용해 두 모듈이 **JDK 21 (`jvmToolchain(21)`)**과 **Kotlin 2.1.0**, **JUnit 5 (`useJUnitPlatform()`)** 설정을 공통으로 상속받도록 구성했습니다.
* `spring-app` 모듈의 운영 코드(`implementation`)에는 `redis-server` 모듈 의존성을 넣지 않았습니다. 두 모듈이 클래스나 메모리를 직접 공유하지 않고 오직 **TCP 소켓(`localhost:6379`)과 RESP 프로토콜**로만 통신하도록 격리해 실제 운영 환경의 Redis 연동과 동일한 조건을 만들었습니다.
* 테스트 코드 실행 시에만 `testImplementation(project(":redis-server"))`를 통해 내장 서버를 자동으로 띄우고 통합 테스트를 수행합니다.

---

## 2. RESP2(REdis Serialization Protocol) 파서와 직렬화기 (Phase 2)

### 무엇을 구현했는가
Redis 클라이언트(`redis-cli`, Spring Lettuce)와 서버가 주고받는 텍스트 및 바이너리 혼합 규격인 **RESP2 프로토콜**의 데이터 모델(`RespValue`), 인코더(`RespEncoder`), 디코더(`RespDecoder`)를 구현했습니다.

### 어떻게 구현했는가
* **타입 안전한 프로토콜 모델링 (`RespValue.kt`)**
  * Kotlin의 `sealed interface`를 활용해 RESP의 5가지 데이터 타입인 `SimpleString`(`+`), `Error`(`-`), `Integer`(`:`), `BulkString`(`$`), `Array`(`*`)를 정의했습니다.
  * `when` 분기문에서 모든 하위 타입을 강제로 처리하게 만들어 누락되는 프로토콜 타입이 없도록 컴파일 타임에 보장했습니다.
* **UTF-8 바이트 길이 기반 직렬화 (`RespEncoder.kt`)**
  * Redis의 `BulkString`은 글자 수가 아니라 **UTF-8 바이트 길이**를 헤더(`$길이\r\n`)로 전송합니다.
  * 한글(`"마이"`는 2글자이지만 UTF-8에서 6바이트)을 스프링과 주고받을 때 데이터가 잘리지 않도록 `text.length` 대신 `text.toByteArray(Charsets.UTF_8).size`로 바이트 길이를 계산해 직렬화했습니다.
* **바이트 스트림 직접 파싱과 인라인 명령어 지원 (`RespDecoder.kt`)**
  * `BufferedReader.readLine()`을 쓰면 `BulkString` 본문 내부에 포함된 개행 문자(`\r\n`)나 멀티바이트 문자를 정확한 바이트 수만큼 끊어 읽을 수 없습니다.
  * 이를 해결하기 위해 `InputStream`에서 직접 바이트를 읽는 커스텀 `readLine()`과 정확한 바이트 배열(`ByteArray(byteLength)`)을 채우는 `decodeBulkString()`을 작성했습니다.
  * 첫 글자가 RESP 접두사(`+`, `-`, `:`, `$`, `*`)로 시작하면 표준 RESP 파싱을 수행하고, 일반 알파벳으로 시작하면 `decodeInlineCommand()`로 분기해 개발자가 `nc localhost 6379`에서 `SET key value`처럼 평문으로 입력해도 배열 명령어로 자동 변환되게 만들었습니다.

---

## 3. 커맨드 디스패처와 스프링 Lettuce 핸드셰이크 연동 (Phase 3 ~ Phase 4)

### 무엇을 구현했는가
네트워크 계층과 명령어 실행 계층을 분리하고, Spring Boot의 기본 Redis 드라이버인 **Lettuce**가 우리 서버를 실제 Redis 서버로 인식해 `StringRedisTemplate`으로 통신할 수 있게 만들었습니다.

### 어떻게 구현했는가
* **관심사 분리 (`CommandDispatcher.kt`)**
  * `MiniRedisServer`는 소켓 채널 입출력만 담당하고, 파싱된 `RespValue`를 해석해 `RedisDatabase`를 호출하는 역할은 모두 `CommandDispatcher`에 위임했습니다.
* **Lettuce 초기 핸드셰이크 프로토콜 협상**
  * Spring Boot 3.x에 포함된 Lettuce 6 클라이언트는 TCP 연결 직후 `HELLO 3` 명령어를 보내 RESP3 지원 여부를 질의합니다.
  * 이에 대해 Redis 표준 폴백 에러인 `-NOPROTO unsupported protocol version`을 반환하도록 구현하여, Lettuce가 연결을 끊지 않고 자동으로 우리가 구현한 **RESP2 프로토콜 모드**로 전환하도록 유도했습니다.
  * 이어지는 `CLIENT SETINFO`, `SELECT`, `INFO` 요청에 정상 응답을 내려주어 `StringRedisTemplate`과 완벽히 호환되게 만들었습니다.
* **동적 포트 주입 통합 테스트 (`SpringRedisIntegrationTest.kt`)**
  * 서버를 `port = 0`으로 기동해 OS로부터 충돌 없는 빈 포트를 할당받고, Spring Test의 `@DynamicPropertySource`를 활용해 실제 바인딩된 포트(`miniRedisServer.boundPort`)를 `spring.data.redis.port` 프로퍼티에 실시간 주입했습니다.

---

## 4. Java NIO `Selector` 기반 싱글 스레드 이벤트 루프 (Phase 5)

### 무엇을 구현했는가
초기의 멀티스레드 블로킹 소켓(`ServerSocket` + 클라이언트당 가상 스레드) 구조를 걷어내고, 실제 Redis의 핵심 아키텍처인 **I/O Multiplexing 기반 싱글 스레드 이벤트 루프**와 원자적 증감 명령어(`INCR`, `DECR`, `INCRBY`, `DECRBY`)를 구현했습니다.

### 어떻게 구현했는가
* **논블로킹 채널과 `Selector` 멀티플렉싱 (`MiniRedisServer.kt`)**
  * `ServerSocketChannel`과 각 클라이언트의 `SocketChannel`을 모두 논블로킹 모드(`configureBlocking(false)`)로 설정하고 하나의 `Selector`에 등록했습니다.
  * 단일 이벤트 루프 스레드가 `selector.select(100)`를 호출해 연결 요청(`OP_ACCEPT`)이나 읽을 데이터가 도착한(`OP_READ`) 채널만 골라서 순차적으로 처리합니다.
* **패킷 파편화(Fragmentation) 및 파이프라이닝(Pipelining) 대응**
  * 논블로킹 소켓에서는 하나의 명령어가 여러 TCP 패킷으로 쪼개져 도착하거나, 반대로 여러 명령어가 한 번에 붙어서 도착할 수 있습니다.
  * 이를 처리하기 위해 각 클라이언트의 `SelectionKey`에 누적 버퍼(`ByteArrayOutputStream`)를 부착했습니다.
  * 데이터를 읽을 때마다 누적 버퍼에 추가한 뒤 `ByteArrayInputStream`의 `mark()`와 `reset()`을 활용해 완성된 명령어들은 반복문으로 모두 실행하고, 아직 덜 도착한 조각 데이터는 `reset()`으로 되돌려 다음 `OP_READ` 이벤트 때 이어서 파싱하도록 구현했습니다.
* **락(Lock) 없는 동시성 제어 (`RedisDatabase.kt`)**
  * 모든 명령어를 단 하나의 이벤트 루프 스레드가 순서대로 실행하므로, 두 스레드가 동시에 저장소를 읽고 쓰는 경쟁 상태(Race Condition)가 원천적으로 불가능합니다.
  * 덕분에 `RedisDatabase` 내부에서 무거운 `ConcurrentHashMap`이나 `synchronized` 블록을 모두 제거하고 일반 `HashMap`만 사용하면서도, 10개 클라이언트가 동시에 100번씩 `INCR`을 호출하는 테스트에서 유실 없이 정확히 `1000`을 보장합니다.

---

## 5. 이중 만료 전략을 통한 TTL 제어 (Phase 6)

### 무엇을 구현했는가
키마다 유효기간(TTL)을 부여하는 `EXPIRE`, `PEXPIRE`, `TTL`, `PTTL`, `PERSIST`, `SET ... EX/PX` 명령어와, 만료된 키를 메모리에서 제거하는 실제 Redis의 **소극적 만료(Lazy Expiration)** 및 **적극적 만료(Active Expiration)** 전략을 구현했습니다.

### 어떻게 구현했는가
* **가상 시계 주입을 통한 결정론적 테스트 (`clock: () -> Long`)**
  * `RedisDatabase` 생성자에 현재 시각을 반환하는 함수(`clock`)를 주입받도록 설계했습니다. 운영 환경에서는 `System.currentTimeMillis()`를 사용하고, 단위 테스트에서는 변수를 조작해 `Thread.sleep` 대기 없이 즉시 시간 경과에 따른 만료를 검증합니다.
* **소극적 만료 (`purgeIfExpired`)**
  * `get`, `exists`, `del`, `incrBy`, `ttl`, `hget` 등 특정 키에 접근하는 모든 메서드의 시작 부분에서 `expires` 맵의 만료 시각을 확인합니다. 만료 시각이 지났다면 즉시 `store`와 `expires`에서 해당 키를 삭제하고 처음부터 없었던 키로 처리합니다.
* **이벤트 루프 결합형 적극적 만료 (`activeExpireCycle`)**
  * 만료 시간을 설정한 뒤 아무도 다시 조회하지 않는 키가 메모리에 방치되는 것을 막기 위해 `MiniRedisServer`의 이벤트 루프(`runEventLoop`)가 `100ms`(초당 10회)마다 `database.activeExpireCycle()`을 호출합니다.
  * 한 번에 모든 키를 전수 검사하면 이벤트 루프가 멈추므로, 실제 Redis 알고리즘과 동일하게 만료 설정된 키 중 최대 20개만 샘플링하여 만료된 키를 지우고, 샘플 중 25%를 초과하는 키가 만료되었다면 즉시 다음 20개 샘플링을 반복합니다.
  * 별도의 청소 스레드를 띄우지 않고 기존 이벤트 루프 스레드가 청소를 수행하므로 `HashMap`에 대한 동시 접근 충돌이 발생하지 않습니다.

---

## 6. 단일 키 공간 합 타입 설계와 `Hash` 자료구조 (Phase 7-1)

### 무엇을 구현했는가
하나의 키 안에 여러 필드와 값을 저장하는 `Hash` 자료구조(`HSET`, `HGET`, `HGETALL`, `HDEL`)와 서로 다른 타입의 명령어를 호출했을 때의 `WRONGTYPE` 에러 방어 로직을 구현했습니다.

### 어떻게 구현했는가
* **`sealed interface RedisValue` 기반 단일 키 공간 통합**
  * 자료구조마다 별도의 맵(`stringStore`, `hashStore`)을 따로 두면 동일한 키가 두 맵에 동시에 존재하는 모순이 생길 수 있고, `DEL`이나 `EXPIRE`를 수행할 때마다 모든 맵을 검사해야 합니다.
  * 이를 방지하기 위해 저장소 값을 표현하는 합 타입 `sealed interface RedisValue`를 도입하고 하위 타입으로 `StringVal(val value: String)`과 `HashVal(val fields: LinkedHashMap<String, String>)`을 정의한 뒤, 단일 `store = HashMap<String, RedisValue>()`에서 모든 키를 통합 관리하도록 재설계했습니다.
  * 이 구조 덕분에 기존의 `del`, `exists`, `expire`, `ttl`, `purgeIfExpired`, `activeExpireCycle`은 단 한 줄의 수정 없이 `Hash` 타입 키에도 그대로 작동합니다.
* **경계에서의 타입 에러 변환 (`RedisWrongTypeException`)**
  * `StringVal`이 저장된 키에 `hset`이나 `hget`을 호출하거나, `HashVal`이 저장된 키에 `get`이나 `incrBy`를 호출하면 저장소가 `RedisWrongTypeException`을 던지고, `CommandDispatcher.dispatch()`가 이를 잡아 Redis 표준 에러인 `-WRONGTYPE Operation against a key holding the wrong kind of value`로 응답합니다.
* **빈 컬렉션 자동 정리**
  * `HDEL`로 해시 내부의 마지막 필드가 삭제되어 `fields.isEmpty()`가 되면, 빈 해시 객체를 남겨두지 않고 `store`와 `expires`에서 키 자체를 즉시 제거해 메모리 누수를 막았습니다.

---

## 7. `ArrayDeque` 기반 `List` 자료구조와 음수 인덱스 범위 조회 (Phase 7-2)

### 무엇을 구현했는가
메시지 큐, 스택, 최근 이력 목록 등에 사용하는 양방향 `List` 자료구조와 `LPUSH`, `RPUSH`, `LPOP`, `RPOP`, `LRANGE`, `LLEN` 명령어를 구현했습니다.

### 어떻게 구현했는가
* **단일 키 공간 확장 (`RedisValue.ListVal`)**
  * Step 7-1에서 설계한 `sealed interface RedisValue`에 `ListVal(val items: ArrayDeque<String>)` 하위 타입 하나만 추가했습니다.
  * 기존 `DEL`, `EXISTS`, `EXPIRE`, `TTL`, `activeExpireCycle`, `WRONGTYPE` 에러 처리가 추가 수정 없이 `List` 키에도 자동으로 적용됩니다.
* **`LinkedList` 대신 `kotlin.collections.ArrayDeque` 선택**
  * `ArrayDeque`는 양쪽 끝 삽입(`addFirst`, `addLast`)과 삭제(`removeFirstOrNull`, `removeLastOrNull`)를 분할 상환 O(1)에 처리하면서도 내부가 원형 배열(Circular Array)이므로 `LRANGE`의 인덱스 조회(`items[i]`)까지 O(1)로 수행합니다.
* **Redis 표준 음수 인덱스 정규화 (`lrange`)**
  * 음수 인덱스가 들어오면 `size + index`로 변환한 뒤 `0`과 `size - 1` 범위로 보정하여, `LRANGE key 0 -1`(전체 조회)이나 `LRANGE key -2 -1`(뒤에서 2개 조회)이 실제 Redis와 동일하게 동작합니다.
  * `LPOP`과 `RPOP`으로 마지막 원소가 빠져나가 `items.isEmpty()`가 되면 `store`와 `expires`에서 키를 자동 삭제합니다.

---

## 8. AOF(Append Only File) 영속성과 재시작 복구 (Phase 7-3)

### 무엇을 구현했는가
인메모리 데이터베이스가 프로세스 종료 시 데이터를 잃어버리는 한계를 보완하기 위해, 변경 명령어를 디스크 파일(`appendonly.aof`)에 순차 기록하고 서버 재시작 시 메모리를 자동 복구하는 **AOF 영속성**을 구현했습니다.

### 어떻게 구현했는가
* **RESP 원문 재사용 (`AofManager.kt`)**
  * 별도의 직렬화 포맷을 새로 만들지 않고 이미 구현한 `RespEncoder`와 `RespDecoder`를 그대로 재사용했습니다.
  * 쓰기 명령어(`SET`, `DEL`, `INCR`, `HSET`, `LPUSH` 등)가 에러 없이 성공했을 때만 `FileOutputStream(aofFile, true)` append 모드로 RESP 바이트를 파일 끝에 추가하고 `flush()`합니다.
* **기동 시 명령어 재생 (`load`)**
  * `MiniRedisServer.start()`가 이벤트 루프에 진입하기 직전 `aofManager.load(commandDispatcher)`를 호출합니다.
  * AOF 파일의 바이트 스트림을 `RespDecoder.decode()`로 끝까지 읽으면서 `CommandDispatcher.dispatch()`에 순서대로 흘려보내 메모리 상태를 재시작 이전과 동일하게 복원합니다.
  * 복구 중에는 `aofManager.append()`가 호출되지 않으므로 파일이 중복으로 불어나지 않습니다.

---

## 9. `SET NX/XX` 조건부 저장과 스프링 분산 락 연동 (Phase 8-1)

### 무엇을 구현했는가
분산 환경에서 여러 스레드나 서버 인스턴스가 동시에 같은 자원에 접근하는 것을 막기 위해 `SET` 명령어의 조건부 저장 옵션(`NX`, `XX`)과 `SETNX` 명령어를 구현하고, Spring Boot의 `setIfAbsent` 기반 분산 락 서비스(`RedisLockService`)를 연동했습니다.

### 어떻게 구현했는가
* **상호 배타적 조건 모델링 (`SetCondition`)**
  * `nx: Boolean`과 `xx: Boolean` 두 개의 플래그를 쓰면 둘 다 `true`인 모순 상태가 컴파일될 수 있습니다. 이를 막기 위해 `ALWAYS`, `ONLY_IF_ABSENT`, `ONLY_IF_EXISTS` 세 가지만 허용하는 `enum class SetCondition`으로 모델링했습니다.
* **만료 키 선제 정리 후 조건 검사**
  * `RedisDatabase.set()` 시작 시점에 `purgeIfExpired(key)`를 먼저 호출합니다. 이전 락 소유자가 장애로 락을 해제하지 못했더라도 TTL이 지나면 `NX` 조건이 키가 없는 것으로 판단하고 새 요청에 락을 부여합니다.
* **AOF 무효 쓰기 기록 차단**
  * `SET ... NX`가 조건 불충족으로 `RespValue.NULL`을 반환한 경우에는 실제로 메모리 상태가 변하지 않았으므로 `MiniRedisServer`가 AOF 파일에 기록하지 않도록 걸러냈습니다.

---

## 10. `HashMap` + `TreeSet` 이중 인덱스 기반 Sorted Set (Phase 8-2)

### 무엇을 구현했는가
실시간 랭킹 보드와 점수 기반 범위 조회에 사용하는 `Sorted Set` 자료구조(`ZADD`, `ZRANGE`, `ZREVRANGE`, `ZSCORE`, `ZRANK`, `ZREM`)를 구현하고, Spring Boot의 `opsForZSet()`과 연동했습니다.

### 어떻게 구현했는가
* **실제 Redis와 동일한 이중 인덱스 구조 (`ZSetVal`)**
  * 실제 Redis의 Sorted Set은 멤버별 점수를 O(1)에 찾는 **Hash Table**과 점수 순서를 O(log N)에 유지하는 **Skip List** 두 자료구조를 함께 유지합니다.
  * Mini Redis에서도 같은 원리를 적용해 `scores: HashMap<String, Double>`과 `sorted: TreeSet<ZSetEntry>`를 조합했습니다.
  * `ZSCORE`는 `HashMap`에서 O(1)로 즉시 응답하고, `ZADD`로 기존 멤버의 점수를 갱신할 때는 `scores`에서 이전 점수를 찾아 `TreeSet`에서 기존 엔트리를 제거한 뒤 새 점수 엔트리를 삽입합니다.
* **점수 오름차순과 동점 사전순 비교 (`ZSetEntry`)**
  * `Comparable<ZSetEntry>`에서 `score`를 먼저 비교하고 동점이면 `member`를 사전순으로 비교해 Redis 표준 정렬 규칙을 그대로 맞췄습니다.
  * 마지막 멤버가 `ZREM`으로 제거되어 비게 되면 다른 컬렉션 자료구조와 마찬가지로 키와 TTL을 함께 정리합니다.

---

## 11. Spring `@Cacheable`, `@CacheEvict` 캐시 추상화 연동 (Phase 8-3)

### 무엇을 구현했는가
Spring Framework의 선언적 캐시 어노테이션(`@EnableCaching`, `@Cacheable`, `@CacheEvict`)이 내부적으로 우리 Mini Redis 서버와 통신하여 캐시 히트, 캐시 미스 저장, 캐시 무효화를 수행하도록 연동했습니다.

### 어떻게 구현했는가
* **UTF-8 JSON 기반 직렬화 설정 (`RedisCacheConfig.kt`)**
  * `RedisCacheConfiguration.defaultCacheConfig()`는 기본값으로 바이너리 형식의 `JdkSerializationRedisSerializer`를 사용합니다.
  * Mini Redis의 문자열 저장소는 UTF-8 텍스트 기반이며 실무에서도 가독성과 호환성을 위해 JSON 직렬화를 표준으로 사용하므로, 키에는 `StringRedisSerializer`, 값에는 `GenericJackson2JsonRedisSerializer`를 적용했습니다.
* **AOP 프록시와 Mini Redis 명령어 흐름 검증 (`ProductCatalogService.kt`)**
  * `@Cacheable(cacheNames = ["products"], key = "#productId")` 호출 시 Spring의 `RedisCacheManager`가 Mini Redis로 `GET products::<id>`를 먼저 조회합니다.
  * 캐시 미스이면 메서드 본문을 실행한 뒤 `PSETEX` 또는 `SET ... PX`로 5분 TTL과 함께 저장하고, 다음 호출부터는 `GET`으로 캐시 히트하여 메서드 본문 실행을 건너뜁니다.
  * `@CacheEvict` 호출 시에는 `DEL products::<id>`를 전송해 캐시를 즉시 무효화합니다.
