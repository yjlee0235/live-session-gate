# live-session-gate

재생을 시작해도 되는지를 판단하는 Kotlin/Spring Boot API입니다. 동시 발급이 한도를 넘는지, 로컬 캐시(L1)와 공유 캐시(L2)에 이전 콘텐츠 값이 남는지 구현을 바꿔 확인합니다.

영상 바이트, DRM 라이선스, 로그인 검사는 이번 범위에서 제외했습니다.

## 문제 1. check-then-act로 한도를 초과 발급한다

활성 세션 수를 읽은 다음 저장을 따로 하면, 두 연산 사이에 같은 값을 읽은 요청이 함께 통과합니다. 한도 2, 활성 1, 잔여 슬롯 1이어도 동시 요청이 모두 승인될 수 있습니다.

```mermaid
flowchart LR
  a["요청 1"] --> seat["race condition<br/>잔여 슬롯 1에 동시 요청 N건이 진입"]
  b["요청 2"] --> seat
  n["요청 N"] --> seat
  seat --> over["발급 N건<br/>한도 초과"]
  classDef hit fill:#fff1f0,stroke:#d4380d,stroke-width:2px
  class seat hit
  linkStyle 0,1,2 stroke:#d4380d,stroke-width:2px
```

## 문제 2. 로컬·공유 캐시가 동시에 미스하면 MySQL 조회가 요청 수만큼 발생하고, 다른 서버 로컬 캐시에 stale이 남는다

로컬 캐시(L1)는 이 서버 메모리의 Caffeine이고, 공유 캐시(L2)는 서버들이 공유하는 Redis입니다. 조회는 로컬 캐시, 공유 캐시, MySQL 순입니다. 둘 다 비어 있으면 조회마다 MySQL로 갑니다. 로컬 캐시는 다른 서버가 읽지 못하므로, A가 공유 캐시를 삭제해도 B는 자기 로컬 캐시의 stale을 반환합니다.

```mermaid
flowchart LR
  a["조회 1"] --> empty["cache stampede<br/>동일 키 미스를 동시 조회 N건이 통과"]
  b["조회 2"] --> empty
  n["조회 N"] --> empty
  empty --> db["MySQL 조회 N회<br/>동일 미스의 중복 조회"]
  classDef hit fill:#fff1f0,stroke:#d4380d,stroke-width:2px
  class empty hit
  linkStyle 0,1,2 stroke:#d4380d,stroke-width:2px
```

```mermaid
flowchart LR
  a["앱 A가 공유 캐시(L2)를 삭제"] --> fresh["A의 다음 조회는 MySQL의 새 값"]
  b["앱 B의 로컬 캐시(L1)는 무효화를 수신하지 못함"] --> stale["로컬 캐시 stale 반환"]
  classDef hit fill:#fff1f0,stroke:#d4380d,stroke-width:2px
  class stale hit
  linkStyle 1 stroke:#d4380d,stroke-width:2px
```

## 구현

### 문제 1

기본 설정에서는 세션 발급을 Redis Lua 한 번으로 처리합니다. 인원 확인과 세션 저장이 한 스크립트라서, 그 사이에 다른 발급이 들어가지 않습니다. 활성 세션 수는 한도를 넘지 않습니다.

활성 수가 한도에 도달하면 새 발급을 거절하고 409를 반환합니다. 재생 중인 세션은 유지합니다. 이 동작의 설정 이름이 `reject`입니다.

`APP_SESSION_FULL_LIMIT_POLICY=evict-lru`로 바꾸면 거절하지 않습니다. 새 발급은 201로 받아들이고, 마지막 heartbeat가 가장 오래된 세션을 끊습니다. 끊긴 세션은 다음 heartbeat에서 410을 받습니다. LIVE는 10초, VOD는 20초 간격입니다.

| 구현 | 한도가 찼을 때 | 재생 중인 세션 |
|---|---|---|
| 조회 후 저장. `limiter-naive` | 잔여 슬롯 1을 읽은 요청이 모두 발급됩니다. 한도를 넘습니다 | 재생 중인 세션은 유지됩니다. Redis 스크립트를 쓰지 않습니다 |
| 스크립트 한 번. `reject` | 새 발급은 409입니다 | 재생 중인 세션은 유지됩니다. 슬롯은 종료나 TTL 만료 후에 반환됩니다. Redis 장애 시 발급은 503입니다 |
| 스크립트 한 번. `evict-lru` | 새 발급은 201입니다 | 마지막 heartbeat가 가장 오래된 세션을 끊습니다. 그 세션의 다음 heartbeat는 410입니다 |

### 문제 2

조회 순서는 아래와 같습니다.

1. 로컬 캐시(L1)는 이 서버 메모리의 Caffeine입니다. 히트하면 그 값을 반환하고 Redis는 조회하지 않습니다.
2. 로컬 캐시에 없으면 공유 캐시(L2)를 봅니다. 공유 캐시는 서버들이 같이 쓰는 Redis입니다. 값이 있으면 반환하고 로컬 캐시에도 넣습니다.
3. 공유 캐시에도 없으면 MySQL에서 읽어 로컬 캐시와 공유 캐시에 넣습니다.

같은 서버에서 동시에 미스한 조회는 single-flight가 MySQL 호출 한 번으로 합칩니다. 서버가 여러 대면 서버 수만큼 MySQL 조회가 발생할 수 있습니다.

콘텐츠를 지우면 공유 캐시(L2)의 그 값을 지우고, Pub/Sub으로 다른 서버의 로컬 캐시(L1)도 지웁니다. 메시지를 못 받은 서버는 로컬 캐시 TTL이 끝날 때까지 이전 값을 줍니다. 로컬 캐시 TTL 기본값은 2초입니다. 공유 캐시는 LIVE 8초, VOD 30초이며, 이 시간에만 ±30% 지터가 붙습니다.

| 구현 | 동시에 미스날 때 | 다른 서버의 로컬 캐시 |
|---|---|---|
| 공유 캐시만. `cache-naive` | 공유 캐시(L2)에 없으면 요청마다 MySQL로 갑니다 | 로컬 캐시가 없어서 다른 서버에 이전 값이 남지 않습니다 |
| 로컬 캐시와 공유 캐시, single-flight, TTL 지터 | 그 서버에서는 MySQL을 한 번 조회합니다 | 지우라는 알림이 없습니다. 로컬 캐시 TTL 전에는 이전 값을 줍니다 |
| 위 구성에 Pub/Sub | 삭제한 뒤 각 서버가 공유 캐시나 MySQL을 다시 읽습니다 | 메시지를 수신한 서버는 로컬 캐시를 삭제합니다. 유실되면 최대 2초입니다. 구독이 재연결되면 그 서버의 콘텐츠 로컬 캐시를 비웁니다 |

`contentId`를 지정하면 그 콘텐츠만 지웁니다. 전체를 지정하면 콘텐츠 로컬 캐시와 공유 캐시 키 `csl:content:*`를 지웁니다. 세션 키는 지우지 않습니다. pre-warm은 측정 전에 두 캐시를 비운 다음 MySQL에서 다시 읽습니다.

## 기술 구성

- 언어·빌드: JDK 21, Kotlin 2.1.21, Spring Boot 3.5.16 MVC, Gradle 8.14.3
- 데이터: Redis 7.4, MySQL 8.4, Caffeine
- 검증: Testcontainers, k6

세션 발급은 Redis Lua가 처리합니다. 콘텐츠 조회는 로컬 캐시(L1, Caffeine), 공유 캐시(L2, Redis), MySQL 순입니다. 로컬 캐시와 single-flight는 서버 프로세스 안에서만 동작합니다. Redis 기본은 한 대입니다. `SPRING_DATA_REDIS_CLUSTER_NODES`에 `host:port`를 쉼표로 주면 Cluster로 붙습니다. 콘텐츠 revision과 콘텐츠 키는 슬롯이 달라 한 스크립트에서 바꾸지 않습니다. 전체 무효화는 키를 훑지 않고 revision을 바꿉니다. 공유 캐시의 revision이 현재 값과 다르면 그 값은 읽지 않습니다.

## 실행

JDK 21과 Docker가 필요합니다.

```bash
git clone https://github.com/yjlee0235/live-session-gate.git
cd live-session-gate
docker compose up -d mysql redis
./gradlew bootRun
```

문제 2는 포트를 나눠 두 프로세스로 봅니다.

```bash
SERVER_PORT=8080 ./gradlew bootRun
SERVER_PORT=8081 ./gradlew bootRun

curl -s http://localhost:8080/v1/contents/live-kickoff >/dev/null
curl -s http://localhost:8081/v1/contents/live-kickoff >/dev/null
curl -s -X POST 'http://localhost:8080/v1/admin/cache/invalidate?contentId=live-kickoff'
curl -s http://localhost:8081/v1/admin/stats
```

8081의 로컬 캐시(L1)가 비면 `dbQueries`나 `l1Misses`가 늘거나, DB 조회에 넣은 80ms 지연이 한 번 보입니다. `GET /`의 `fullLimitPolicy`가 `reject`인지 `evict-lru`인지 알려 줍니다.

```bash
docker compose --profile app up -d --build
docker compose up -d prometheus grafana
```

앱 `http://localhost:8080` · Prometheus `http://localhost:9090` · Grafana `http://localhost:3000` (`admin` / `admin`)

Prometheus는 호스트 8080만 수집합니다. 호스트 앱과 Compose 앱을 같이 띄우면 포트가 겹칩니다. 종료는 `docker compose --profile app down`이고, DB까지 지울 때만 `-v`를 붙입니다.

```bash
curl -i -X POST http://localhost:8080/v1/sessions \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1' \
  -d '{"userId":"user-limit-2","contentId":"live-kickoff","deviceId":"phone"}'
```

## 요청 경로

매니페스트 URL은 실제 영상을 가리키지 않습니다. 이 앱은 세션과 메타만 반환합니다.

```mermaid
flowchart LR
  client["클라이언트<br/>k6 · curl"]

  subgraph api ["Media API"]
    session["세션 발급 · 하트비트 · 종료"]
    meta["콘텐츠 메타"]
    l1["로컬 캐시 L1<br/>Caffeine"]
  end

  mysql[("MySQL<br/>계정 · 이용권 · 콘텐츠")]
  redis[("Redis<br/>세션 Lua · 공유 캐시 L2")]

  client --> session
  client --> meta
  session --> mysql
  session --> redis
  meta --> l1
  l1 -->|"로컬 캐시 미스"| redis
  meta -->|"공유 캐시 미스"| mysql
```

## API

| 메서드 | 경로 | 동작 |
|---|---|---|
| POST | `/v1/sessions` | 발급. 새 세션 201, 같은 기기 200, 한도 초과 409. `evict-lru`면 끊긴 세션 id가 본문에 있습니다 |
| POST | `/v1/sessions/{id}/heartbeat` | TTL 연장. 끊긴 세션은 410 |
| DELETE | `/v1/sessions/{id}` | 자리 반환. 이미 끊긴 세션도 204 |
| GET | `/v1/contents/{id}` | 콘텐츠 메타 |
| POST | `/v1/admin/cache/invalidate?contentId=` | 해당 콘텐츠의 공유 캐시(L2)와, 구독 중인 서버의 로컬 캐시(L1)를 삭제 |
| POST | `/v1/admin/cache/invalidate-all` | 콘텐츠 로컬 캐시와 공유 캐시(`csl:content:*`)를 삭제 |
| POST | `/v1/admin/cache/prewarm?contentId=` | 로컬 캐시와 공유 캐시를 지운 뒤 MySQL에서 읽어 다시 넣음 |
| GET | `/v1/admin/stats` | 로컬·공유 캐시 카운트와 발급 카운트 |

로컬 DB에는 `user-limit-1`, `user-limit-2`, `user-limit-4`가 들어 있고 한도는 1, 2, 4입니다. 콘텐츠는 `live-kickoff`(LIVE), `vod-sample`(VOD)입니다. 같은 `Idempotency-Key`와 같은 본문이면 같은 세션을 돌려주고, 본문이 다르면 409입니다. 세션 TTL은 30초, 이 키는 5분입니다.

## 테스트

```bash
./gradlew --no-daemon build
```

통합 테스트는 Docker가 필요합니다. `limiter-naive` 테스트는 한도를 넘는 발급이 나오는지 확인하고, 기본 `reject` 테스트는 409가 나오는지 확인합니다. 실행 조건은 [검증 기록](docs/verification.md)에 있습니다.

## 비교 실행

프로필은 앱을 다시 시작해야 적용됩니다.

```bash
./gradlew bootRun
./gradlew bootRun --args='--spring.profiles.active=limiter-naive'
./gradlew bootRun --args='--spring.profiles.active=cache-naive'
```

로컬 캐시(L1), single-flight, TTL 지터, Pub/Sub은 `APP_CACHE_L1_ENABLED`, `APP_CACHE_SINGLE_FLIGHT_ENABLED`, `APP_CACHE_TTL_JITTER_ENABLED`, `APP_CACHE_L1_PUBSUB_INVALIDATION_ENABLED`로 각각 끌 수 있습니다. 한도가 찼을 때의 동작은 `APP_SESSION_FULL_LIMIT_POLICY=reject` 또는 `evict-lru`입니다.

부하 테스트는 Docker Compose 2.24+와 Python 3.9+입니다. Docker에 CPU 6개, 메모리 4GiB 이상을 할당합니다.

```bash
python3 scripts/load-test.py cache
python3 scripts/load-test.py cache --mode naive
python3 scripts/load-test.py sessions
python3 scripts/load-test.py sessions --mode naive
```

세션 스크립트 기본값은 한도 2, 동시 요청 20입니다. 캐시 스크립트 기본값은 80 RPS, 15초, 3회입니다. 결과 파일은 `metrics-raw/load-test/<실행 ID>/`에 저장됩니다. 머신이 다르면 숫자도 다릅니다. 측정값은 아직 없습니다.

이미 떠 있는 앱은 호스트의 k6로 볼 수 있습니다. 한도 초과 발급은 `k6/session-limit-race.js`, 로컬·공유 캐시 미스는 `k6/cache-stampede-spike.js`, 서버 두 대의 로컬 캐시 무효화는 `k6/l1-pubsub-invalidation.js`입니다. `k6/session-evict-lru.js`는 `fullLimitPolicy`가 `evict-lru`가 아니면 시작 직후 실패합니다.
