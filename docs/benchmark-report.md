# Mini Redis 성능 벤치마크 리포트

Kotlin과 Java NIO `Selector` 기반 싱글 스레드 이벤트 루프로 구현한 Mini Redis의 실제 처리량(TPS)과 지연 시간(p50, p95, p99)을 측정하고, 자료구조별 성능 특성과 핫 패스 최적화 효과를 분석한 문서입니다.

---

## 1. 테스트 환경 및 조건

| 항목 | 설정 |
| :--- | :--- |
| 실행 환경 | macOS, JDK 21, Kotlin 2.1.0 |
| 서버 구조 | `MiniRedisServer` (Java NIO `Selector` 싱글 스레드 이벤트 루프, AOF 비활성화, 명령어 로깅 비활성화) |
| 동시 클라이언트 수 | `10`개 (`TCP_NODELAY = true`) |
| 워밍업 요청 수 | `2,000`건 (JVM JIT 컴파일러 워밍업) |
| 시나리오별 측정 요청 수 | `20,000`건 (총 `120,000`건 본 측정) |
| 측정 도구 | [MiniRedisBenchmark.kt](../redis-server/src/main/kotlin/com/miniredis/server/benchmark/MiniRedisBenchmark.kt) |

---

## 2. 시나리오별 측정 결과 (핫 패스 최적화 적용 후)

| Scenario | Requests | Elapsed (ms) | Throughput (ops/sec) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `PING` | 20,000 | 205.9 | **97,113** | 0.093 | 0.087 | 0.159 | 0.206 |
| `SET` | 20,000 | 183.5 | **108,987** | 0.082 | 0.078 | 0.139 | 0.171 |
| `GET` | 20,000 | 176.9 | **113,056** | 0.080 | 0.076 | 0.136 | 0.166 |
| `INCR` | 20,000 | 181.8 | **110,039** | 0.081 | 0.076 | 0.140 | 0.171 |
| `HSET` | 20,000 | 184.6 | **108,314** | 0.082 | 0.078 | 0.141 | 0.170 |
| `ZADD` | 20,000 | 213.2 | **93,800** | 0.094 | 0.088 | 0.171 | 0.218 |

---

## 3. 결과 분석

### 1) 싱글 스레드 이벤트 루프의 초당 10만+ TPS 달성
* `GET`은 **113,056 ops/sec**, `INCR`은 **110,039 ops/sec**, `SET`은 **108,987 ops/sec**를 기록했습니다.
* 10개의 클라이언트 스레드가 동시에 `INCR bench:counter`를 경합하는 시나리오에서도 락(`synchronized` / `ConcurrentHashMap`) 경합 없이 단일 이벤트 루프 스레드가 순차 처리하면서 `p99` 지연 시간 **0.171 ms**를 유지했습니다.

### 2) 자료구조 시간 복잡도가 실제 수치에 반영됨
* **`O(1)` 해시 기반 연산 (`GET`, `SET`, `INCR`, `HSET`):** 모두 약 **108,000 ~ 113,000 ops/sec**, 평균 지연 시간 `0.080 ~ 0.082 ms` 구간에 균일하게 분포했습니다.
* **`O(log N)` 트리 기반 연산 (`ZADD`):** `HashMap` 점수 조회와 함께 `TreeSet`(Red-Black Tree)의 기존 엔트리 제거 및 재정렬 비용이 추가되므로 약 **93,800 ops/sec**(평균 `0.094 ms`)로 `O(1)` 명령어 대비 약 15% 낮은 처리량을 보였습니다.
* **초기 JIT 워밍업 구간 (`PING`):** 첫 번째 측정 시나리오인 `PING`이 `97,113 ops/sec`로 `GET`보다 소폭 낮게 나온 것은, `2,000`건의 짧은 워밍업 직후 C2 JIT 컴파일이 진행 중이었기 때문입니다.

### 3) 적용한 핫 패스 최적화 항목 (Step 9-2)
1. **동기 콘솔 로깅 제거 (`enableCommandLogging = false`):** 싱글 스레드 이벤트 루프 안에서 매 명령어마다 실행되던 `println()`(동기 stdout I/O)을 기본 비활성화하여 I/O 블로킹을 제거했습니다.
2. **서버 측 `TCP_NODELAY` 활성화:** `handleAccept()`에서 클라이언트 채널에 `TCP_NODELAY`를 적용해 `+OK\r\n`, `+PONG\r\n` 같은 소형 응답 패킷의 Nagle 지연과 Delayed ACK 스파이크를 방지했습니다.
3. **Zero-copy Fast Path 읽기:** 패킷이 조각나지 않은 일반 요청에서는 중간 `ByteArray` 복사와 `ByteArrayOutputStream.toByteArray()` 할당을 건너뛰고 `readBuffer.array()`를 직접 디코딩합니다.
4. **고빈도 응답 바이트 캐싱:** `RespValue.OK`, `RespValue.PONG`, `RespValue.NULL`의 UTF-8 바이트 배열을 정적 캐시로 재사용해 GC 부하를 줄였습니다.

---

## 4. 공식 C 기반 Redis와의 구조적 차이 및 향후 개선 여지

* **메모리 모델과 GC:** 공식 Redis는 C 언어의 `jemalloc`과 직접 포인터 조작으로 GC 정지 시간(Stop-the-world)이 없지만, Mini Redis는 JVM 위에서 동작하므로 `RespDecoder`의 문자열 객체 생성과 단기 객체 GC 비용이 존재합니다.
* **네트워크 이벤트 루프:** 공식 Redis는 플랫폼별 네이티브 `kqueue`(macOS) / `epoll`(Linux)을 직접 호출하며, Java NIO `Selector` 역시 macOS에서는 내부적으로 `kqueue`를 사용하지만 `SelectionKey` 객체 래핑 오버헤드가 존재합니다.
* **추가 최적화 여지:** `RespDecoder`를 `InputStream` 대신 `ByteBuffer` 직접 파싱으로 전환하고 응답 쓰기 시 소켓 버퍼가 가득 찼을 때 `OP_WRITE` 큐잉을 도입하면 대용량 파이프라이닝 구간에서도 처리량을 더욱 끌어올릴 수 있습니다.

---

## 5. 직접 재현하는 방법

### 1) 내장 Mini Redis 자체 벤치마크 실행
IDE에서 `MiniRedisBenchmark.kt`의 `main()`을 실행하거나 Gradle로 실행합니다:

```bash
./gradlew :redis-server:run -PmainClass=com.miniredis.server.benchmark.MiniRedisBenchmarkKt
```

### 2) 외부 서버(단독 Mini Redis 또는 공식 Redis) 대상 동일 조건 비교
비교할 서버를 `6379` 포트에 띄운 뒤 `--host`와 `--port` 인자를 전달해 실행합니다:

```bash
# 예: 10개 클라이언트, 시나리오당 20,000건 요청
--host 127.0.0.1 --port 6379 --clients 10 --requests 20000 --warmup 2000
```
