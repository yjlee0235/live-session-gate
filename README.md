# live-session-gate

라이브 재생 시작 시 몰리는 요청에서 **동시시청 한도 정합성**과 **캐시 스탬피드**를 재현하고 비교하는 Kotlin/Spring Boot 프로젝트입니다.

- 동시시청 제한: Redis Lua의 원자적 처리와 비원자적 check-then-act 구현 비교
- 콘텐츠 메타: Caffeine L1 + 공유 Redis L2, single-flight, TTL 지터, pre-warm 비교
- 캐시 무효화: Redis Pub/Sub으로 각 앱의 Caffeine eviction 전파, 조회 중 무효화 경쟁 방어
- 검증: 실제 Redis/MySQL 통합 테스트, k6 부하 스크립트, Prometheus/Grafana

영상 전송·DRM을 구현하지 않으며, 관리 API와 시드 계정은 로컬 실험용입니다. 사용자 인증·권한 검사는 구현 범위에 포함하지 않습니다.

## 아키텍처

### AS IS 현재 구현

재생 제어만 담당합니다. 매니페스트 URL은 스텁이며 영상 바이트와 DRM 라이선스는 나가지 않습니다. 앱이 여러 대여도 L1과 single-flight는 프로세스 안에서만 동작하고, Redis는 단일 서버 기준입니다.

```mermaid
flowchart LR
  client["클라이언트<br/>k6 · curl"]

  subgraph api ["Media API · Spring Boot MVC"]
    session["세션 발급 · 하트비트 · 종료"]
    meta["콘텐츠 메타 조회"]
    l1["Caffeine L1<br/>앱 프로세스 단위"]
  end

  mysql[("MySQL<br/>계정 · 이용권 · 콘텐츠")]
  redis[("Redis<br/>세션 Lua · 멱등성 · 공유 L2")]
  prom["Prometheus"]
  grafana["Grafana"]

  client --> session
  client --> meta
  session -->|"계정 · 한도"| mysql
  session -->|"원자적 슬롯"| redis
  meta --> l1
  l1 -->|"L1 미스"| redis
  meta -->|"L2 미스. 앱이 MySQL 조회"| mysql
  session -->|"/actuator/prometheus"| prom
  meta --> prom
  prom --> grafana
```

공유 L2에 값이 없을 때 앱이 MySQL에서 원본을 조회합니다. 인스턴스 사이 L1 무효화는 [공유 캐시와 인스턴스 간 L1 무효화](#공유-캐시와-인스턴스-간-l1-무효화)에, 이 구성을 띄우는 검증 환경은 [부하 테스트 아키텍처](#부하-테스트-아키텍처)에 그렸습니다.

### TO BE 영상과 DRM 연동

아래는 실제 재생과 라이선스를 붙일 때의 개념도입니다. **아직 구현하지 않았습니다.** Media API는 재생 URL과 인증 정보만 돌려주고, 매니페스트·세그먼트와 DRM 라이선스는 그 바깥 경로로 둡니다.

```mermaid
flowchart LR
  player["플레이어"]

  subgraph control ["재생 제어"]
    api["Media API<br/>계정 · 이용권 · 재생 정책 · 세션"]
    store[("계정 · 이용권 · 세션 저장소")]
  end

  subgraph delivery ["미디어 전달"]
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

측정해야 할 항목은 [부하 테스트 아키텍처](#부하-테스트-아키텍처)의 확장 설명을 따릅니다. 재생 시작·끊김·복호화는 이 HTTP 테스트만으로 확인하지 않습니다.

## 기술 구성

- 언어·빌드: JDK 21, Kotlin 2.1.21, Spring Boot 3.5.16 MVC, Gradle 8.14.3
- 데이터: Redis 7.4, MySQL 8.4, Caffeine
- 검증: Testcontainers, k6

요청 경로는 위의 AS IS 그림과 같습니다. 세션은 Redis Lua로, 콘텐츠 메타는 Caffeine L1 → Redis L2 → MySQL로 내려가며 키 단위 single-flight와 TTL 지터를 탑니다. 메트릭은 `/actuator/prometheus`에서 Prometheus를 거쳐 Grafana로 갑니다.

Lua 스크립트는 만료 슬롯 정리, 같은 기기 재사용, 한도 검사, 슬롯 추가를 한 번에 처리합니다. Redis 장애 시 세션 발급은 HTTP 503으로 거절합니다. 하트비트는 TTL을 연장하고 종료는 슬롯을 반환합니다.

single-flight와 L1은 **앱 프로세스 단위**입니다. 여러 앱 인스턴스 사이의 원본 조회 중복까지 막는 분산 single-flight는 구현하지 않았습니다. Caffeine `maximumSize` 퇴출은 W-TinyLFU이고, LRU라는 말은 동시시청 한도가 가득할 때의 세션 정책에만 씁니다.

동시시청 기본 정책은 `reject`입니다. `app.session.full-limit-policy=evict-lru`이면 한도가 가득할 때 activity ZSET에서 last-heartbeat가 가장 오래된 세션을 acquire Lua 안에서 내보내고 새 세션을 발급합니다. 밀려난 세션의 다음 heartbeat는 410 `SESSION_EVICTED`입니다. 발급 응답의 `evictedSessionId`와 채널 `csl:session:evicted`로도 알립니다. SSE는 넣지 않았습니다. 클라이언트는 이미 LIVE 10초·VOD 20초마다 heartbeat를 보내고, 알림이 유실되어도 tombstone이 410을 보정합니다.

사용자 세션 키는 `csl:user:{userId}:slots|devices|activity|session:{sessionId}` hash tag로 같은 슬롯에 있습니다. `csl:sid:{sessionId}` 인덱스는 Java에서만 다룹니다. 만료 ID를 미리 모르는 정리는 스크립트 안에서 같은 hash tag 키를 조립하므로, Cluster가 KEYS 선언을 엄격히 요구하면 회색 지대입니다. 로컬 기본 구성은 단일 Redis이고 Cluster는 띄우지 않습니다. 키 스키마가 바뀌었으므로 기존 세션은 무효입니다. Lua의 현재 시각은 Redis `TIME`입니다. `flush`와 `pruneExpired`는 Lua로 원자화했고, sid 인덱스 삭제만 Java가 이어서 합니다. 세션 generation은 넣지 않았습니다. 늦은 heartbeat가 이미 잃은 세션을 덮지 못하게 하는 후속입니다.

## 공유 캐시와 인스턴스 간 L1 무효화

Redis L2가 모든 앱 인스턴스가 사용하는 **global cache**입니다. 별도 캐시 서버를 추가하지 않습니다. 각 앱은 자신의 Caffeine L1을 유지하며, 같은 Redis의 `csl:cache:invalidate` 채널을 구독합니다. `app.cache.l1-pubsub-invalidation-enabled=false`이면 발행과 구독을 끄고, 호출된 인스턴스의 L1과 공유 L2만 지웁니다.

```mermaid
flowchart TB
  appA["앱 A<br/>invalidate contentId"]
  lua["Redis Lua<br/>revision 변경 + 공유 L2 DEL + PUBLISH"]
  l1a["앱 A<br/>해당 Caffeine 항목 제거"]
  l1b["앱 B · C · …<br/>해당 Caffeine 항목 제거"]
  next["다음 조회<br/>공유 L2 → 없으면 MySQL"]

  appA --> lua
  lua --> l1a
  lua --> l1b
  l1b --> next
```

- 순서는 공유 revision 변경, L2 삭제, `PUBLISH`, 그리고 호출 인스턴스의 L1 즉시 제거입니다. 로컬 L1은 구독 왕복을 기다리지 않습니다. 다른 인스턴스는 메시지를 받은 뒤 자기 L1만 지웁니다.
- 메시지 예시는 `{"contentId":"live-kickoff","scope":"ONE","originInstanceId":"..."}`입니다. `scope=ALL`이면 `contentId`는 null이고 구독 앱의 L1 전체를 비웁니다.
- 수신자는 **자기 L1만 제거**합니다. Redis 삭제나 재발행을 하지 않아 전파 루프가 생기지 않습니다.
- prewarm은 먼저 무효화를 전파하고 원본을 다시 조회해 L2/L1을 채웁니다. 다른 앱은 다음 조회에서 갱신된 L2를 사용합니다.
- L1 미스 시 공유 revision과 로컬 generation을 캡처합니다. 로더 완료 후 Lua에서 revision이 같을 때만 L2에 저장하고, 로컬 generation도 같을 때만 L1에 저장합니다. 무효화 전에 시작된 조회가 오래된 값을 재삽입하는 것을 막습니다.
- single-flight 키에도 revision/generation을 포함하므로 무효화 이후의 요청이 이전 조회에 합쳐지지 않습니다. 공유 revision은 모든 콘텐츠에 공통이어서 다른 키의 무효화도 진행 중인 저장을 취소할 수 있습니다. 이미 캐시된 다른 키는 유지됩니다.
- 구독이 성립할 때마다 L1 전체를 비웁니다. 초기 구독뿐 아니라 연결 복구·재구독에도 적용해 끊긴 동안 놓친 이벤트를 보완합니다.

Pub/Sub 전파는 **비동기이며 메시지를 영속 보관·재전송하지 않습니다** (at-most-once). 이벤트가 처리되기 전이나 구독이 끊긴 동안에는 기존 L1을 반환할 수 있습니다. 구독이 성립할 때 L1 전체를 비우는 것은 `RedisMessageListenerContainer`의 재구독에 맡기고, 재연결 루프를 따로 짜지 않습니다. 놓친 메시지의 stale 상한은 `app.cache.l1-ttl`(기본 2초)입니다. L2는 LIVE 8초, VOD 30초입니다. L1 hit마다 Redis revision을 다시 읽지는 않습니다. 저장 시점의 공유 revision이 달라진 값은 L1·L2에 다시 넣지 않습니다.

DB 직접 수정, Redis 직접 DEL/만료는 이 앱의 이벤트를 발행하지 않습니다. 콘텐츠 변경 후에는 반드시 앱의 무효화 또는 prewarm 경로를 호출합니다. L2가 먼저 만료돼도 L1은 자기 TTL까지 남을 수 있습니다.

전체 제거는 작은 로컬 실험을 위해 Lua 내부에서 `csl:content:*`를 `KEYS`로 열거합니다. 데이터가 많으면 Redis를 막으므로 운영 규모에서는 네임스페이스 세대 전환 같은 방식이 필요합니다. 이 구현 역시 단일 Redis 기준이며 Redis Cluster는 지원 대상으로 검증하지 않았습니다.

## 로컬 실행

필수: JDK 21, Docker/Compose. Gradle은 포함된 wrapper를 사용합니다.

```bash
git clone https://github.com/yjlee0235/live-session-gate.git
cd live-session-gate
docker compose up -d mysql redis
./gradlew bootRun
```

같은 MySQL·Redis를 보고 포트만 다르게 두 인스턴스를 띄울 수 있습니다. Compose의 `app` 서비스는 8080 하나라 호스트에서 실행합니다.

```bash
docker compose up -d mysql redis
SERVER_PORT=8080 ./gradlew bootRun
# 다른 터미널
SERVER_PORT=8081 ./gradlew bootRun

curl -s http://localhost:8080/v1/contents/live-kickoff >/dev/null
curl -s http://localhost:8081/v1/contents/live-kickoff >/dev/null
curl -s -X POST 'http://localhost:8080/v1/admin/cache/invalidate?contentId=live-kickoff'
curl -s http://localhost:8081/v1/contents/live-kickoff
curl -s http://localhost:8081/v1/admin/stats
```

B의 L1이 비워졌다면 원본 조회 지연(기본 80ms)이 한 번 보이거나, B의 `dbQueries` / `l1Misses`가 늘어납니다. 현재 정책은 `GET /`의 `fullLimitPolicy`로 확인합니다.

전체 앱을 컨테이너로 실행할 수도 있습니다.

```bash
docker compose --profile app up -d --build
```

관측 도구는 선택 사항입니다.

```bash
docker compose up -d prometheus grafana
```

앱: `http://localhost:8080` · Prometheus: `http://localhost:9090` · Grafana: `http://localhost:3000` (`admin` / `admin`)

Prometheus는 호스트의 8080 포트를 한 번만 수집합니다. 호스트 앱과 Compose 앱은 동시에 실행하지 않습니다. Grafana 대시보드는 자동 등록됩니다.

```bash
curl -fsS http://localhost:8080/
curl -i -X POST http://localhost:8080/v1/sessions \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1' \
  -d '{"userId":"user-limit-2","contentId":"live-kickoff","deviceId":"phone"}'
```

종료: `docker compose --profile app down`. 실험용 DB 데이터까지 삭제할 때만 `-v`를 추가합니다.

## 부하 테스트 아키텍처

현재 구현은 Media API의 재생 제어 경로를 대상으로 합니다. 제품 경계는 [AS IS](#as-is-현재-구현)와 같고, 아래는 그 경로를 재는 **검증 환경**입니다. 재생 요청을 받아 동시시청 한도를 확인하고 메타데이터·매니페스트 URL을 반환합니다. 매니페스트 URL은 스텁이며 영상 바이트나 DRM 라이선스는 전송하지 않습니다.

```mermaid
flowchart TB
  py["호스트<br/>Python 실행 스크립트<br/>초기화 · 워밍업 · 반복 · 결과 보관"]

  subgraph bench ["독립 Compose · 내부 네트워크 · 호스트 포트 없음"]
    k6["k6<br/>1 CPU / 512 MiB"]
    app["Media API<br/>2 CPU / 1 GiB · JVM 힙 512 MiB<br/>Caffeine L1은 프로세스 안"]
    redis[("Redis<br/>0.5 CPU / 256 MiB · maxmemory 128 MiB")]
    mysql[("MySQL<br/>1 CPU / 1 GiB · buffer pool 128 MiB")]
  end

  py --> k6
  k6 -->|"준비: /actuator/health · 설정 검증<br/>워밍업 · 측정 HTTP app:8080"| app
  app -->|"계정 · 이용권 · 콘텐츠 원본"| mysql
  app -->|"세션 Lua · 공유 L2"| redis
```

k6 측정은 세션 동시 요청이거나 콘텐츠 고정 RPS입니다. 세션 실험은 승인·거절·활성 세션·한도 초과 수를, 캐시 실험은 콘텐츠 요청의 지연·처리량·HTTP 오류·DB 조회 증가량을 기록합니다. Prometheus/Grafana는 이 전용 환경에서 실행하지 않습니다.

실제 영상·DRM과 연동할 경우 Media API의 범위와 미디어 전달 경로를 분리합니다. 그 경계는 [TO BE](#to-be-영상과-drm-연동) 그림이며 아직 구현하지 않았습니다. 재생 URL·인증 정보는 Media API가 반환하고, 매니페스트·세그먼트는 CDN을 거쳐 오리진·패키저로, DRM 라이선스는 라이선스 프록시를 거쳐 라이선스 서비스로 갑니다.

영상 전송에는 인코딩·패키징된 HLS/DASH 매니페스트와 세그먼트가 필요합니다([CloudFront 설명](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/on-demand-streaming-video.html)). DRM은 플레이어의 라이선스 요청을 검증하고 정책을 적용해 라이선스 서비스와 연동하는 경로가 추가됩니다([Widevine 설명](https://developers.google.com/widevine/drm/overview)).

확장 시에는 Media API 지연·오류 외에 CDN 처리량·캐시 적중률·오리진 부하와 라이선스 발급·갱신·만료·권한 거절을 별도로 측정해야 합니다. 실제 재생 시작 시간·끊김·복호화 성공 여부는 DRM을 지원하는 실제 플레이어·기기에서 검증해야 하며, 현재 k6 HTTP 테스트만으로 확인할 수 없습니다.

## 자원 제한 환경으로 부하 테스트

필수: Docker Compose 2.24+, Python 3.9+. Docker에 CPU 6개 이상·메모리 4 GiB 이상을 할당합니다. macOS/Linux 또는 Windows의 WSL 환경에서 실행합니다. 앱·DB·Redis·k6는 모두 컨테이너로 실행하므로 호스트의 JDK·k6 설치는 필요하지 않습니다.

```bash
# 기본: 매번 초기화, 10초 워밍업, 80 RPS × 15초 측정, 3회 반복
python3 scripts/load-test.py cache
python3 scripts/load-test.py cache --mode naive

# 동시시청: 한도 2, 동시 요청 20, 3회 반복
python3 scripts/load-test.py sessions
python3 scripts/load-test.py sessions --mode naive

# 캐시 미리 적재 후 시작
python3 scripts/load-test.py cache --prewarm
```

`--runs`와 `--warmup`은 공통 조건, `--rate`·`--duration`은 캐시 부하, `--vus`는 세션 동시 요청 수를 바꿉니다. 비교군에서는 동일한 값을 사용합니다. `cache --mode naive`는 L1·single-flight·지터를 끄고, `sessions --mode naive`는 리미터만 바꿉니다. 기본 세션 TTL이 30초이므로 세션 레이스는 그 안에 끝나는 작은 부하로 실행합니다.

반복마다 새 DB 볼륨·Redis·앱을 시작해 시드 데이터와 JVM/L1 상태를 초기화합니다. 준비 확인과 워밍업을 마치면 측정 스크립트가 세션 또는 L1/L2 캐시를 비웁니다. `--prewarm`은 측정 직전에 캐시를 미리 채웁니다. 이때의 준비 요청과 DB 조회는 측정 통계에서 제외합니다. 종료·실패 시에는 해당 실험의 컨테이너·네트워크·볼륨만 정리하며 개발용 환경은 별도로 유지합니다. SIGKILL·Docker 중단 시에는 남은 프로젝트와 잠금 디렉터리를 수동 정리해야 할 수 있습니다.

`compose.load-test.yml`은 공식 이미지의 멀티 아키텍처 digest를 고정하고 CPU·메모리·swap 한도를 명시합니다. JVM은 힙 512 MiB·논리 CPU 2개·G1 GC·Virtual Threads off로 고정합니다. k6 스크립트는 실행 중 외부 JavaScript를 다운로드하지 않습니다.

결과는 `metrics-raw/load-test/<실행 ID>/`에 저장합니다.

- `environment.json`: 소스 커밋·수정 여부·실행 파일 SHA-256·호스트 CPU 모델·Docker CPU/메모리·아키텍처·버전·실행 조건
- `run-N/`: 실제 Compose 설정·서버와 k6의 자원 한도·이미지 ID·아키텍처·단계별 로그·k6 원자료
- `summary.json`: 반복별 결과와 중앙값. 각 반복의 요청이 1,000건 미만이면 p95/p99 중앙값 생략
- `status.json`: 실험 성공 여부. 오류·누락된 부하(`dropped_iterations`)·Lua 한도 초과·자원 제한 미적용·OOM은 실패 처리

CPU 한도는 CPU 시간 상한이며 성능을 동일하게 만드는 예약이 아닙니다. 다른 프로그램·컨테이너를 줄이고 같은 머신에서 전후를 비교하세요. ARM과 x86은 각 아키텍처의 이미지를 네이티브로 실행하며, 머신이 다르면 절대 응답시간·처리량과 비원자적 레이스의 초과 수가 달라질 수 있습니다. CPU·디스크·Docker VM·스케줄링·TTL 지터 차이도 남습니다. 결과에는 모든 반복과 편차를 함께 확인해야 합니다.

## API

| 메서드 | 경로 | 동작 |
|---|---|---|
| POST | `/v1/sessions` | `userId`, `contentId`, `deviceId`로 발급. 신규 201, 재사용 200, 한도 초과 409. `evict-lru`면 201 본문에 `evictedSessionId`, `evictedDeviceId` |
| POST | `/v1/sessions/{id}/heartbeat` | TTL 연장. 선택 본문 `positionMs`는 응답에만 반영. 밀려난 세션은 410 `SESSION_EVICTED` |
| DELETE | `/v1/sessions/{id}` | 슬롯 반환. 이미 밀려난 세션은 204 |
| GET | `/v1/contents/{id}` | 캐시를 통한 콘텐츠 메타 조회 |
| GET | `/v1/admin/stats` | 설정 플래그, DB 조회 수, 캐시 hit/miss, 발급 카운트 |
| GET / DELETE | `/v1/admin/sessions?userId=` | 활성 세션 조회 / 초기화 |
| POST | `/v1/admin/cache/invalidate?contentId=` | 공유 L2 제거 + 모든 구독 앱의 해당 L1 제거 |
| POST | `/v1/admin/cache/invalidate-all` | 공유 L2와 모든 구독 앱의 L1 전체 제거 |
| POST | `/v1/admin/cache/prewarm?contentId=` | 이전 값 무효화 전파 후 콘텐츠 캐시 미리 적재 |
| GET | `/actuator/prometheus` | 메트릭 |

시드 계정: `user-limit-1`, `user-limit-2`, `user-limit-4` (한도 1/2/4). 콘텐츠: `live-kickoff` (LIVE), `vod-sample` (VOD).

선택 헤더 `Idempotency-Key`는 사용자별로 요청 콘텐츠·기기를 연결합니다. 키 유효기간 중 다른 요청 본문으로 재사용하면 409입니다. 같은 요청은 활성 세션을 재사용하고, 세션이 종료되거나 만료되면 새 세션을 발급합니다. 기본 세션 TTL은 30초, 키 유효기간은 5분입니다.

## 로컬 테스트

```bash
./gradlew --no-daemon build
```

통합 테스트에 Docker가 필요합니다. MySQL은 Testcontainers로 시작합니다. Redis 테스트는 Testcontainers 또는 별도로 시작한 임시 `redis-server`를 사용하며 기존 localhost Redis 데이터를 사용하지 않습니다.

주요 검증은 한도보다 많은 동시 요청, 기기 재사용, TTL 만료, 하트비트/종료, 멱등성 충돌·재시도, Redis 장애 응답, 캐시 미스 병합·무효화·pre-warm, 두 캐시의 L1 Pub/Sub, LRU 퇴출 순서와 410입니다. 기본 정책 `reject`의 409는 그대로입니다. `naive` 테스트는 의도적으로 한도 초과를 재현합니다.

코드를 변경한 뒤 로컬에서 위 명령으로 테스트와 빌드를 확인합니다.

로컬 확인 결과와 조건은 [검증 기록](docs/verification.md)에 정리했습니다.

## 비교 실험

프로필을 바꿀 때 앱을 재시작합니다. 한 번에 한 조건만 변경합니다.

```bash
./gradlew bootRun                                             # Lua + 보호 캐시
./gradlew bootRun --args='--spring.profiles.active=limiter-naive'
./gradlew bootRun --args='--spring.profiles.active=cache-naive'  # Redis만, 고정 TTL
./gradlew bootRun --args='--spring.profiles.active=cache-protected'
```

개별 캐시 기법은 `APP_CACHE_L1_ENABLED`, `APP_CACHE_SINGLE_FLIGHT_ENABLED`, `APP_CACHE_TTL_JITTER_ENABLED`, `APP_CACHE_L1_PUBSUB_INVALIDATION_ENABLED`로 제어합니다. 세션 정책은 `APP_SESSION_FULL_LIMIT_POLICY=reject` 또는 `evict-lru`입니다. `VIRTUAL_THREADS=true`는 선택 사항입니다. 원본 조회의 인위 지연은 `app.cache.db-query-delay`로 조절합니다.

기존에 실행한 앱에서 수동으로 실험하려면 호스트에 k6를 설치한 뒤 아래 명령을 사용합니다. 위 전용 스크립트는 이 설치가 필요하지 않습니다.

```bash
mkdir -p metrics-raw
k6 run k6/session-limit-race.js
k6 run -e RATE=80 -e DURATION=15s k6/cache-stampede-spike.js
k6 run -e RATE=80 -e DURATION=15s -e PREWARM=true -e INVALIDATE=false k6/cache-stampede-spike.js
```

공통 환경 변수: `BASE_URL`, `CONTENT_ID`. 세션 실험: `USER_ID`, `LIMIT`, `VUS` (기본 한도 2, VU 20). 캐시 실험: `RATE`, `DURATION`, `PREWARM`, `INVALIDATE`.

세션 스크립트는 실행마다 새로운 기기·멱등성 키를 사용합니다. 캐시 스크립트의 `compact` 결과는 콘텐츠 요청만으로 p95/p99·RPS·에러율을 집계하고 준비 단계 이후 DB 조회 증가량을 기록합니다. 원자료 JSON은 `metrics-raw/`에 저장하며 다음 실행에서 같은 이름을 덮어쓰므로 비교 전에 별도 보관합니다.

측정값은 **로컬 부하 테스트**로만 해석합니다. 비교 시 커밋·기기·프로필·플래그·요청 수를 함께 기록하고, 워밍업 후 같은 조건을 3회 측정해 중앙값을 사용합니다. p95/p99 비교는 요청이 1,000건 이상일 때만 사용합니다. 아직 수행하지 않은 성능 비교 수치는 기재하지 않습니다.

인스턴스 두 대 L1 무효화는 `k6/l1-pubsub-invalidation.js`로, A(`ORIGIN_URL`, 기본 8080)에서 invalidate한 뒤 B(`BASE_URL`, 기본 8081)를 조회합니다. evict-lru는 `k6/session-evict-lru.js`로, 앱 정책이 `evict-lru`일 때만 실행합니다. 칸은 실측 후에만 채웁니다.

| 조건 | 인스턴스 수 | RPS | 지속 시간 | 요청 수 | B L1 miss | B DB 조회 수 | p95 (ms, k6) | 비고 |
|---|---|---|---|---|---|---|---|---|
| Pub/Sub off, A에서 invalidate 후 B 조회 | 2 | ○ | ○ | ○ | ○ | ○ | ○ | 로컬 부하 테스트 |
| Pub/Sub on, 동일 시나리오 | 2 | ○ | ○ | ○ | ○ | ○ | ○ | 로컬 부하 테스트 |

| 조건 | 계정 한도 | 동시 요청 수 | 승인 | 거절(409) | 활성 세션 | 한도 초과 발급 수 | evicted heartbeat(410) |
|---|---|---|---|---|---|---|---|
| Lua + reject | 2 | 20 | ○ | ○ | ○ | ○ | ○ |
| Lua + evict-lru | 2 | 20 | ○ | ○ | ○ | ○ | ○ |
| Lua + evict-lru | 4 | ○ | ○ | ○ | ○ | ○ | ○ |
