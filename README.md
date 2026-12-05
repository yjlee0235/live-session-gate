# live-session-gate

대규모 라이브 스트리밍 시작 시점의 Burst 트래픽 환경에서 발생하는 **동시시청 한도 정합성 붕괴**, **캐시 스탬피드**, **다중 인스턴스 L1 캐시 불일치**를 재현하고, 방어 아키텍처를 정량적으로 검증하는 프로젝트입니다.

> **범위 안내**: 미디어 서비스의 **Control Plane**—동시시청 세션 발급·유지·해제와 콘텐츠 메타데이터 조회—에 집중합니다. 매니페스트 URL은 스텁이며 영상 스트림 전송·DRM 라이선스·사용자 인증 및 인가는 구현 범위에서 제외합니다.

---

## 1. 문제 정의 및 실험 설계

라이브 방송 시작 직전 트래픽이 일시에 몰리면 Control Plane에서 세 가지 동시성·성능 문제가 집중적으로 발생합니다. 이 프로젝트는 각 문제에 대해 대조군 `naive`와 방어 구현 `protected`를 전환 가능하게 구성해 현상을 재현하고 검증합니다.

### 실험 1. 동시시청 한도 초과 발급
- **문제**: 애플리케이션 레벨 `GET → 한도 검사 → SET`의 비원자적 Check-Then-Act 경쟁 조건으로 동시 요청 시 한도 초과 발급 발생
- **가설**: 만료 정리·기기 재사용·한도 검사·슬롯 등록을 Redis Lua 단일 스크립트로 원자 실행하면, 동시 요청이 몰려도 초과 발급 `0건`을 보장할 수 있다
- **방어 아키텍처**:
  - Redis Lua 기반 원자적 슬롯 할당 (`ZSET` + `HASH`)
  - `Idempotency-Key` 기반 요청 멱등성 보장
  - Redis 장애 시 Fail-Closed `503` 차단
- **검증 방법**: `limiter=naive` (20ms 인위 지연) vs. `limiter=lua` — k6 동시 요청 레이스 (`VUS=20`, 한도 `2`)

### 실험 2. 콘텐츠 메타 캐시 스탬피드
- **문제**: 인기 라이브 핫키 `live-kickoff`의 동시 만료·콜드 스타트 시 대량 미스가 원본 DB로 직행해 지연 폭증과 DB 과부하 유발
- **가설**: L1/L2 2계층 캐시에 프로세스 내 Single-Flight와 TTL 지터를 결합하면, 캐시 무효화 직후 스파이크 부하에서도 원본 DB 조회를 1회로 억제하고 꼬리 지연을 안정화할 수 있다
- **방어 아키텍처**:
  - 2계층 캐시: Caffeine L1 + 공유 Redis L2
  - 프로세스 내 Single-Flight로 동시 미스 요청 병합
  - L2 TTL 지터 ±30%로 동시 만료 분산
  - 방송 전 Cache Warming으로 콜드 스타트 미스 제거
- **검증 방법**: `cache-naive` (L2 단독·고정 TTL) vs. `cache-protected` — k6 고정 RPS 스파이크 (`80 RPS × 15s`, DB 지연 `80ms`)

### 실험 3. 다중 인스턴스 L1 캐시 불일치
- **문제**: 로컬 L1 캐시가 타 인스턴스의 무효화·갱신을 인지하지 못하거나, 진행 중이던 구 로더가 무효화 직후 구 데이터를 캐시에 다시 덮어쓰는 경쟁 발생
- **가설**: Redis Pub/Sub 무효화 전파에 공유 `revision`·로컬 `generation` 버전 검증을 결합하면, 동시 무효화 경쟁과 네트워크 단절 상황에서도 구 데이터 재삽입과 L1 불일치를 차단할 수 있다
- **방어 아키텍처**:
  - Redis Pub/Sub 기반 인스턴스 간 L1 무효화 전파
  - 공유 `revision`·로컬 `generation` 버전 검증으로 구 데이터 재삽입 차단
  - Pub/Sub 재구독 시 L1 전체 초기화로 단절 구간 이벤트 누락 복구
- **검증 방법**: 다중 인스턴스 모사 통합 테스트 (`CountDownLatch` 기반 결정적 경쟁 제어, 6개 시나리오)

### 핵심 검증 결과 요약

자원 상한—App `2 vCPU / 1 GiB`, MySQL `1 vCPU / 1 GiB`, Redis `0.5 vCPU / 256 MiB`—을 격리한 로컬 Docker 환경(Apple M4 Pro)에서 실측한 핵심 결과입니다. 상세 조건과 회차별 수치, 해석상 한계는 **[실험 및 검증 리포트](docs/verification.md)**와 **[벤치마크 원자료](docs/benchmarks/2026-11-28-validation.json)**에서 확인할 수 있습니다.

| 검증 영역 | 실험 조건 | 관측 결과 | 상세 링크 |
|---|---|---|---|
| **회귀·통합 테스트** | 실제 MySQL 8.4 / Redis 7.4, Testcontainers | **36 / 36 통과** — 실패·스킵 0, Pub/Sub L1 경쟁 시나리오 6종 포함 | [2. 기능 정합성 테스트](docs/verification.md#2-기능-정합성-및-회귀-테스트) |
| **동시시청 한도 레이스** | 한도 `2` 계정, 20개 기기 동시 요청, `VUS=20` | **Lua**: 3회 모두 승인 `2` · 거절 `18` · **초과 발급 `0`**<br>**Naive 분기 확인**: 승인 `20` · **초과 발급 `18`** 재현 | [3.1 동시시청 한도 경쟁 실험](docs/verification.md#31-동시시청-한도-경쟁-실험) |
| **보호 캐시 스파이크** | 직전 캐시 무효화 후 `80 RPS × 15s`, 10s 워밍업, 3회 중앙값, DB 지연 `80ms` | 요청 `1,201건` · 달성 `80.06 RPS` · **p95 `2.70 ms`** · **p99 `6.12 ms`** · 오류 `0%` · **부하 구간 DB 조회 `1회`** (차단율 99.92%) | [3.2 콘텐츠 메타 캐시 스파이크 실험](docs/verification.md#32-콘텐츠-메타-캐시-스파이크-실험) |
| **하네스 장애·정리** | 측정 중 실험용 `app` 컨테이너 강제 중지 | `exit 1` · `success: false` 감지, 전용 컨테이너·볼륨·잠금 `0` 잔류 | [3.3 장애 주입 및 정리 경로 검증](docs/verification.md#33-장애-주입-및-정리-경로-검증) |

> **해석 주의**: `cache --mode naive`와 `--prewarm` 분기는 동작 확인용 짧은 구간 `20 RPS × 3s` 1회로만 실행되어 표본 60~61건이 1,000건 미만이므로, 위 `80 RPS × 15s` 보호 캐시 중앙값과 직접 성능 비교하지 않습니다. 동일 조건 A/B 비교 절차와 검증 경계는 [4. 검증 범위 및 해석상 한계](docs/verification.md#4-검증-범위-및-해석상-한계)에 명시했습니다.

---

## 2. 아키텍처

### AS-IS | 현재 구현 · Control Plane

클라이언트 요청은 Media API에서 동시시청 한도 검증과 콘텐츠 메타 조회를 수행합니다. Caffeine L1과 Single-Flight는 앱 프로세스 단위로 동작하며, Redis는 단일 서버 기준입니다.

```mermaid
flowchart LR
  client["클라이언트<br/>k6 · curl"]

  subgraph api ["Media API · Spring Boot MVC"]
    session["세션 발급 · 하트비트 · 종료"]
    meta["콘텐츠 메타 조회"]
    l1["Caffeine L1<br/>앱 프로세스 단위"]
  end

  mysql[("MySQL 8.4<br/>계정 · 이용권 · 콘텐츠")]
  redis[("Redis 7.4<br/>세션 Lua · 멱등성 · 공유 L2 · Pub/Sub")]
  prom["Prometheus"]
  grafana["Grafana"]

  client --> session
  client --> meta
  session -->|"계정 · 이용권 한도"| mysql
  session -->|"원자적 슬롯 제어"| redis
  meta --> l1
  l1 -->|"L1 미스"| redis
  meta -->|"L2 미스 · Single-Flight"| mysql
  session -->|"/actuator/prometheus"| prom
  meta --> prom
  prom --> grafana
```

### TO-BE | 미디어 전송 및 DRM 확장 경계 · 미구현 개념도

실제 스트리밍 서비스로 확장할 경우 Media API는 재생 정책 검증과 재생 URL·인증 토큰 발급만 담당하고, 대역폭이 큰 HLS/DASH 매니페스트·세그먼트 전송([CloudFront 가이드](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/on-demand-streaming-video.html))과 DRM 라이선스 발급([Widevine 개요](https://developers.google.com/widevine/drm/overview))은 별도 Data Plane으로 분리합니다.

```mermaid
flowchart LR
  player["플레이어"]

  subgraph control ["Control Plane"]
    api["Media API<br/>계정 · 이용권 · 재생 정책 · 세션"]
    store[("계정 · 이용권 · 세션 저장소")]
  end

  subgraph delivery ["Data Plane"]
    cdn["CDN"]
    origin["미디어 오리진 · 패키저"]
  end

  subgraph license ["DRM"]
    proxy["라이선스 프록시"]
    drm["DRM 라이선스 서비스"]
  end

  player -->|"재생 요청"| api
  api --> store
  api -->|"재생 URL · 인증 정보"| player
  player -->|"매니페스트 · 세그먼트"| cdn
  cdn --> origin
  player -->|"라이선스 요청"| proxy
  proxy --> drm
```

> 확장 시에는 Media API 지표 외에 CDN 캐시 적중률·오리진 부하, DRM 라이선스 발급·갱신·거절, 실제 플레이어 기기의 재생 시작 시간·버퍼링·복호화 성공률을 별도로 측정해야 합니다.

### 기술 스택

- **Application**: JDK 21, Kotlin 2.1.21, Spring Boot 3.5.16 MVC, Gradle 8.14.3
- **Storage & Cache**: MySQL 8.4 + Flyway, Redis 7.4 (Lettuce · Lua · Pub/Sub), Caffeine L1
- **Verification & Observability**: Testcontainers, Grafana k6 2.4.0, Micrometer / Prometheus / Grafana

---

## 3. 핵심 메커니즘 및 실험 원리

### 3.1 동시시청 한도 제어 — Check-Then-Act 경쟁 조건 vs. Redis Lua 원자화

**문제 상황**: 한도가 `2`인 계정에 20개 기기가 동시에 재생을 요청할 때, 애플리케이션이 Redis에서 현재 활성 세션 수를 읽고(`ZCARD`) 한도 미만이면 등록하는(`ZADD`) 2단계 Check-Then-Act 구조에서는 여러 요청이 동시에 한도 검사를 통과해 초과 발급이 발생합니다.

**해결 방식**:
- **Redis 자료구조**:
  - `ZSET` `csl:user:{userId}:slots` — 사용자별 활성 슬롯 (score = 만료 시각 ms)
  - `HASH` `csl:user:{userId}:devices` — 기기별 세션 매핑
  - `HASH` `csl:session:{sessionId}` — 세션 메타데이터
- **단일 스크립트 원자 실행 (`acquire.lua`)**: 별도 분산 락 없이 Redis 싱글 스레드에서 아래 4단계를 한 번에 실행합니다.
  1. 만료 슬롯 정리 (`ZRANGEBYSCORE` / `ZREMRANGEBYSCORE`)
  2. 동일 `deviceId` 활성 세션 존재 시 재사용 (`REUSED`, HTTP `200`)
  3. 활성 슬롯 수 검사 (`ZCARD >= limit`이면 `DENIED`, HTTP `409`)
  4. 신규 슬롯 등록 및 TTL 설정 (`GRANTED`, HTTP `201`)

```mermaid
sequenceDiagram
  autonumber
  participant R1 as 기기 A 요청
  participant R2 as 기기 B 요청
  participant App as Media API
  participant Redis as Redis

  Note over R1,Redis: 대조군 naive — 한도 2, 현재 활성 1
  R1->>App: POST /v1/sessions
  R2->>App: POST /v1/sessions
  App->>Redis: R1: ZCARD slots -> 1 (통과)
  App->>Redis: R2: ZCARD slots -> 1 (통과)
  Note over App: 20ms 경쟁 구간 교차
  App->>Redis: R1: ZADD slots -> 활성 2 (201)
  App->>Redis: R2: ZADD slots -> 활성 3, 한도 초과 (201)

  Note over R1,Redis: 방어 구현 lua — 한도 2, 현재 활성 1
  R1->>App: POST /v1/sessions
  R2->>App: POST /v1/sessions
  App->>Redis: R1: EVAL acquire.lua (만료 정리 + 검사 + ZADD)
  Redis-->>App: GRANTED, 활성 2 (201)
  App->>Redis: R2: EVAL acquire.lua (ZCARD == 2)
  Redis-->>App: DENIED, 활성 2 (409 Conflict)
```

- **멱등성 및 장애 정책**:
  - `Idempotency-Key` 헤더(기본 TTL `5m`)는 사용자별 `contentId`·`deviceId`를 바인딩합니다. 동일 요청 재시도는 활성 세션을 재사용하고, 만료·종료 후 재시도는 신규 발급하며, 상이한 본문 재사용은 `409 Conflict`를 반환합니다.
  - Redis 장애 시 초과 발급을 허용하지 않는 Fail-Closed 정책으로 `503 Service Unavailable`을 반환합니다.
  - 기본 세션 TTL은 `30s`이며 하트비트(권장 주기 `LIVE 10s` / `VOD 20s`)로 TTL을 연장하고, 종료 API로 슬롯을 즉시 회수합니다.

---

### 3.2 콘텐츠 메타 캐시 스탬피드 방어 — L1/L2 + Single-Flight + TTL 지터

**문제 상황**: 인기 라이브 핫키 `live-kickoff`가 만료되거나 무효화된 직후 초당 수십~수백 건의 조회가 동시에 들어오면, 모든 요청이 캐시 미스를 겪으며 원본 DB로 직행해 DB 커넥션 고갈과 꼬리 지연 폭증을 유발합니다.

**해결 방식**:
- **다계층 캐시**: 프로세스 내 Caffeine L1(최대 `10,000`건, TTL `45s`)과 공유 Redis L2(`LIVE 8s` / `VOD 30s`)를 2단계로 배치합니다.
- **프로세스 내 Single-Flight**: `ConcurrentHashMap<String, CompletableFuture<ContentMetadata>>` 기반으로 동일 키의 동시 미스를 병합합니다. 선행 요청 1건만 `putIfAbsent`를 선점해 원본 DB를 조회하고, 후속 요청들은 해당 `CompletableFuture.join()`으로 결과를 공유받습니다.
- **TTL 지터 및 Cache Warming**: L2 TTL에 `±30%` 지터(`jitter-ratio: 0.3`)를 적용해 다수 키의 동시 만료를 분산하며, 방송 시작 전 `/v1/admin/cache/prewarm` API로 캐시를 사전 적재해 콜드 스타트 미스를 `0`으로 낮춥니다.

```mermaid
sequenceDiagram
  autonumber
  participant C1 as 요청 1 (Leader)
  participant CN as 요청 2..N (Followers)
  participant L1 as Caffeine L1
  participant SF as SingleFlight
  participant L2 as Redis L2
  participant DB as MySQL (80ms 지연)

  C1->>L1: GET live-kickoff -> MISS
  CN->>L1: GET live-kickoff -> MISS
  C1->>L2: GET live-kickoff -> MISS
  CN->>L2: GET live-kickoff -> MISS

  C1->>SF: putIfAbsent(key, future) -> 선점 성공
  CN->>SF: putIfAbsent(key, future) -> 기존 future 대기

  SF->>DB: SELECT content (1회만 실행)
  DB-->>SF: ContentMetadata 반환
  SF->>L2: Lua 조건부 SET (TTL ±30% 지터)
  SF->>L1: L1 적재
  SF-->>C1: 결과 반환
  SF-->>CN: 동일 결과 공유 반환 (DB 추가 조회 0)
```

- **실험 검증**: 캐시를 강제 비운 직후 `80 RPS × 15s` 부하(총 1,201건)를 가했을 때, DB 조회는 단 `1회`만 발생했고 3회 중앙값 기준 `p95 2.70 ms`, `p99 6.12 ms`를 유지했습니다.

---

### 3.3 다중 인스턴스 L1 무효화 및 구 데이터 재삽입 방어

**문제 상황**: 앱 인스턴스가 여러 대일 때 앱 A가 콘텐츠를 무효화해도 앱 B의 로컬 L1에는 구 값이 최대 `45s` 동안 남습니다. 더 까다로운 경우는 **무효화 직전에 시작된 느린 DB 조회**가 무효화 완료 이후에 끝나면서 구 데이터를 L2와 L1에 다시 덮어쓰는 경쟁입니다.

**해결 방식**:
- **Redis Pub/Sub 전파**: 무효화 시 Redis Lua 스크립트가 공유 `revision`을 갱신하고 L2 키를 삭제한 뒤 `csl:cache:content:invalidate` 채널로 `{"contentId":"live-kickoff"}` 또는 전체 제거 `{"contentId":null}` 이벤트를 발행합니다.
- **전파 루프 차단**: 구독 인스턴스는 자기 프로세스의 L1만 제거하며 Redis 삭제·재발행을 하지 않습니다. 요청을 처리한 앱 A는 비동기 수신을 기다리지 않고 `finally`에서 즉시 자기 L1을 비웁니다.
- **재구독 복구**: 최초 구독 및 네트워크 단절 후 재구독이 성립할 때마다 L1 전체를 비워 단절 구간 중 누락된 이벤트를 보완합니다.

```mermaid
flowchart TB
  appA["앱 A<br/>invalidate contentId"]
  lua["Redis Lua<br/>공유 revision 갱신 + L2 DEL + PUBLISH"]
  l1a["앱 A<br/>동기 L1 제거 · finally"]
  l1b["앱 B · C · …<br/>Pub/Sub 수신 후 자기 L1만 제거"]
  next["다음 조회<br/>공유 L2 → 미스 시 MySQL"]

  appA --> lua
  lua --> l1a
  lua --> l1b
  l1b --> next
```

- **구 데이터 재삽입 방어 및 Single-Flight 격리**:
  - L1 미스 시점에 **공유 Redis `revision`**과 **로컬 `generation`**을 함께 캡처합니다.
  - Single-Flight 키를 `localGeneration:sharedRevision:contentId`로 구성해 무효화 이후 신규 요청이 무효화 이전 로더에 합류하지 않도록 격리합니다.
  - 원본 DB 조회 완료 후 `content-cache-store.lua`가 현재 Redis `revision`과 캡처한 `revision`을 비교해 일치할 때만 L2에 저장하고, 로컬 `generation`도 일치할 때만 L1에 저장합니다.

```mermaid
sequenceDiagram
  autonumber
  participant AppB as 앱 B (느린 로더)
  participant AppA as 앱 A (무효화 요청)
  participant Redis as Redis (L2 + Revision + Pub/Sub)
  participant DB as MySQL

  AppB->>Redis: revision 조회 -> rev=1 캡처 (local gen=1)
  AppB->>DB: SELECT live-kickoff (구 데이터 조회 중...)

  AppA->>Redis: EVAL content-cache-invalidate.lua
  Note over Redis: revision 1 -> 2 갱신, L2 DEL, PUBLISH
  Redis-->>AppB: Pub/Sub 무효화 수신 -> L1 제거, local gen 1 -> 2

  DB-->>AppB: 구 데이터 v1 반환
  AppB->>Redis: EVAL content-cache-store.lua (expected rev=1)
  Redis-->>AppB: 현재 rev=2 != 1 -> L2 저장 거부 (0 반환)
  Note over AppB: local gen=2 != 1 -> L1 저장도 스킵 (구 데이터 재삽입 차단)
```

#### 설계상 트레이드오프 및 현재 제약

- **Single-Flight 범위**: 프로세스 단위만 병합합니다. 다중 인스턴스 간 동시 미스 중복까지 차단하려면 분산 Single-Flight나 분산 락이 필요합니다.
- **Pub/Sub 일관성**: 메시지 영속 보관·재전송이 없는 비동기 전파여서 지연 구간에는 구 L1이 반환될 수 있습니다. 재구독 시 L1 전체 초기화와 TTL 만료로 최종 일관성에 수렴하며, 강한 일관성이 필요하면 L1 우회 또는 버전 키 전략을 검토해야 합니다.
- **외부 직접 변경 미감지**: DB 직접 수정이나 Redis 직접 `DEL`·만료는 무효화 이벤트를 발행하지 않습니다. `L1 TTL 45s > L2 LIVE 8s`이므로 데이터 변경 시 반드시 앱 무효화 또는 Cache Warming API를 경유해야 합니다.
- **전체 무효화 비용**: 로컬 실험용으로 Lua 내부에서 `KEYS csl:content:*`를 사용합니다. 운영 규모에서는 Redis 블로킹을 피하기 위해 네임스페이스 버전 키 전환 방식이 필요합니다.
- **Redis 토폴로지**: 단일 Redis 서버 기준이며, Redis Cluster 다중 키 Lua 해시태그 및 Sharded Pub/Sub은 검증 대상에서 제외했습니다.

---

## 4. 로컬 실행

**필수 환경**: JDK 21, Docker / Docker Compose (Gradle은 내장 Wrapper 사용)

```bash
git clone https://github.com/yjlee0235/live-session-gate.git
cd live-session-gate

# 1. MySQL · Redis 기동 후 호스트에서 앱 실행
docker compose up -d mysql redis
./gradlew bootRun
```

전체 스택을 컨테이너로 실행하거나 Prometheus/Grafana 관측 스택을 함께 띄울 수 있습니다.

```bash
# 컨테이너로 앱까지 일괄 실행 (호스트 ./gradlew bootRun과 동시 실행 금지)
docker compose --profile app up -d --build

# 관측 도구 기동 (Grafana 대시보드 자동 프로비저닝)
docker compose up -d prometheus grafana
```

- **App**: `http://localhost:8080` · **Prometheus**: `http://localhost:9090` · **Grafana**: `http://localhost:3000` (`admin` / `admin`)

```bash
# 동작 확인: 시드 계정 user-limit-2, 한도 2
curl -fsS http://localhost:8080/
curl -i -X POST http://localhost:8080/v1/sessions \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1' \
  -d '{"userId":"user-limit-2","contentId":"live-kickoff","deviceId":"phone"}'

# 종료: DB 볼륨까지 삭제할 때만 -v 추가
docker compose --profile app down
```

---

## 5. 재현 가능한 부하 테스트 및 비교 실험

### 5.1 자원 격리 하네스 — `scripts/load-test.py`

부하 측정의 재현성을 확보하기 위해 `compose.load-test.yml`은 공식 멀티 아키텍처 이미지 Digest를 고정하고, 호스트 포트를 열지 않는 독립 네트워크에서 컨테이너별 cgroup CPU·메모리·Swap 상한을 강제합니다. 반복마다 새 DB 볼륨·Redis·App을 기동해 JVM JIT 및 캐시 상태를 초기화하며, 종료·실패 시 실험 전용 자원만 자동 정리합니다.

```mermaid
flowchart TB
  py["호스트 오케스트레이터 · scripts/load-test.py<br/>환경 초기화 · 워밍업 · 반복 실행 · 중앙값 집계"]

  subgraph bench ["독립 Compose 스택 · 내부 네트워크 · 호스트 포트 비노출"]
    k6["k6 2.4.0<br/>1.0 vCPU / 512 MiB"]
    app["Media API<br/>2.0 vCPU / 1 GiB · Heap 512 MiB · G1GC"]
    redis[("Redis 7.4<br/>0.5 vCPU / 256 MiB · maxmemory 128 MiB")]
    mysql[("MySQL 8.4<br/>1.0 vCPU / 1 GiB · buffer pool 128 MiB")]
  end

  py --> k6
  k6 -->|"헬스체크 · 워밍업 · 측정 · app:8080"| app
  app -->|"계정 · 이용권 · 콘텐츠 원본"| mysql
  app -->|"세션 Lua · 공유 L2"| redis
```

**필수 환경**: Docker Compose 2.24+, Python 3.9+, Docker 할당 자원 CPU 6코어 이상 · 메모리 4 GiB 이상 (호스트 JDK·k6 설치 불필요)

```bash
# 캐시 스탬피드 비교: 매회 환경 초기화, 10s 워밍업, 80 RPS × 15s, 3회 반복
python3 scripts/load-test.py cache
python3 scripts/load-test.py cache --mode naive      # L1 · Single-Flight · TTL 지터 비활성
python3 scripts/load-test.py cache --prewarm         # 측정 직전 캐시 사전 적재

# 동시시청 한도 레이스 비교: 한도 2, 동시 요청 20, 3회 반복
python3 scripts/load-test.py sessions
python3 scripts/load-test.py sessions --mode naive   # 비원자적 Check-Then-Act
```

- **CLI 옵션**: 공통 `--runs`, `--warmup` / 캐시 `--rate`, `--duration` / 세션 `--vus` (비교군 간 동일 값 유지)
- **산출물 `metrics-raw/load-test/<실행 ID>/`**:
  - `environment.json`: 커밋 해시·수정 여부·스크립트 SHA-256·호스트 CPU·Docker 사양·실행 조건
  - `run-N/`: 적용된 Compose 설정·실제 cgroup 자원 한도·이미지 ID·단계별 로그·k6 원자료
  - `summary.json`: 반복별 지표와 중앙값 (표본 1,000건 미만 시 p95/p99 중앙값 생략)
  - `status.json`: 성공 여부 — HTTP 오류·`dropped_iterations`·Lua 한도 초과·자원 한도 미적용·OOM 발생 시 자동 실패

> **측정 해석 원칙**: CPU cgroup 상한은 CPU 시간 상한이지 성능 예약이 아닙니다. 전후 비교는 동일 머신에서 백그라운드 부하를 최소화한 상태로 수행하며, 단일 수치가 아닌 3회 반복 전체와 편차를 함께 확인합니다. 세부 검증 기록은 [docs/verification.md](docs/verification.md)를 참조하세요.

### 5.2 프로필별 수동 실행 — 호스트 k6

기동 중인 로컬 앱에서 개별 플래그 조합을 수동으로 실험할 때는 Spring 프로필 또는 환경 변수를 전환합니다. 프로필 변경 시 앱 재시작이 필요합니다.

```bash
./gradlew bootRun                                                # 기본: Lua + 보호 캐시
./gradlew bootRun --args='--spring.profiles.active=limiter-naive'
./gradlew bootRun --args='--spring.profiles.active=cache-naive'  # L2 단독, 고정 TTL
./gradlew bootRun --args='--spring.profiles.active=cache-protected'
```

- **세부 플래그**: `APP_CACHE_L1_ENABLED`, `APP_CACHE_SINGLE_FLIGHT_ENABLED`, `APP_CACHE_TTL_JITTER_ENABLED`, `VIRTUAL_THREADS` (`compose.load-test.yml`에서는 재현성을 위해 `false` 고정), `app.cache.db-query-delay` (기본 `80ms`)

```bash
mkdir -p metrics-raw
k6 run k6/session-limit-race.js
k6 run -e RATE=80 -e DURATION=15s k6/cache-stampede-spike.js
k6 run -e RATE=80 -e DURATION=15s -e PREWARM=true -e INVALIDATE=false k6/cache-stampede-spike.js
```

---

## 6. API 명세

시드 데이터: 계정 `user-limit-1` · `user-limit-2` · `user-limit-4` (한도 1/2/4), 콘텐츠 `live-kickoff` (`LIVE`) · `vod-sample` (`VOD`).

| 메서드 | 경로 | 설명 |
|---|---|---|
| `POST` | `/v1/sessions` | `userId`, `contentId`, `deviceId`로 세션 발급 (`Idempotency-Key` 선택). 신규 `201`, 기기 재사용 `200`, 한도 초과/키 충돌 `409`, Redis 장애 `503` |
| `POST` | `/v1/sessions/{id}/heartbeat` | 세션 TTL 연장 (`positionMs` 선택 본문은 응답에만 반영) |
| `DELETE` | `/v1/sessions/{id}` | 활성 세션 종료 및 슬롯 즉시 반환 |
| `GET` | `/v1/contents/{id}` | L1 → L2 → MySQL Single-Flight 경로로 콘텐츠 메타 조회 |
| `GET` | `/v1/admin/stats` | 활성 캐시/리미터 플래그, DB 조회 수, L1/L2 hit·miss, 세션 발급 통계 |
| `GET` / `DELETE` | `/v1/admin/sessions?userId=` | 특정 계정의 활성 세션 조회 / 초기화 |
| `POST` | `/v1/admin/cache/invalidate?contentId=` | 공유 L2 삭제 + 모든 구독 인스턴스의 해당 L1 제거 |
| `POST` | `/v1/admin/cache/invalidate-all` | 공유 L2 및 모든 구독 인스턴스의 L1 전체 제거 |
| `POST` | `/v1/admin/cache/prewarm?contentId=` | 기존 값 무효화 전파 후 원본 재조회로 L2/L1 사전 적재 |
| `GET` | `/actuator/prometheus` | Prometheus 스크래핑용 메트릭 |

---

## 7. 로컬 빌드 및 회귀 테스트

```bash
./gradlew --no-daemon build
```

Docker가 실행 중이어야 하며, MySQL은 Testcontainers로, Redis는 Testcontainers 또는 격리된 임시 `redis-server`로 기동해 로컬 Redis 데이터를 오염시키지 않습니다. 상세 테스트 항목과 검증 이력은 [실험 및 검증 리포트](docs/verification.md)를 참조하세요.
