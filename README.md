# live-session-gate

라이브 재생 시작 시 몰리는 요청에서 **동시시청 한도 정합성**과 **캐시 스탬피드**를 재현하고 비교하는 Kotlin/Spring Boot 프로젝트입니다.

- 동시시청 제한: Redis Lua의 원자적 처리와 비원자적 check-then-act 구현 비교
- 콘텐츠 메타: Caffeine L1 + Redis L2, single-flight, TTL 지터, pre-warm 비교
- 검증: 실제 Redis/MySQL 통합 테스트, k6 부하 스크립트, Prometheus/Grafana

영상 전송·DRM을 구현하지 않으며, 관리 API와 시드 계정은 로컬 실험용입니다. 사용자 인증·권한 검사는 구현 범위에 포함하지 않습니다.

## 기술 구성

JDK 21 · Kotlin 2.1.21 · Spring Boot 3.5.16 MVC · Gradle 8.14.3 · Redis 7.4 · MySQL 8.4 · Caffeine · Testcontainers · k6

```text
k6 / curl → Spring Boot MVC
              ├─ 세션 발급/하트비트/종료 → Redis Lua
              └─ 콘텐츠 조회 → Caffeine L1 → Redis L2 → MySQL
                                  + 키 단위 single-flight / TTL 지터
              └─ /actuator/prometheus → Prometheus → Grafana
```

Lua 스크립트는 만료 슬롯 정리, 같은 기기 재사용, 한도 검사, 슬롯 추가를 한 번에 처리합니다. Redis 장애 시 세션 발급은 HTTP 503으로 거절합니다. 하트비트는 TTL을 연장하고 종료는 슬롯을 반환합니다.

single-flight와 L1은 **앱 프로세스 단위**입니다. 여러 앱 인스턴스 사이의 원본 조회 중복까지 막는 분산 single-flight는 구현하지 않았습니다. Redis Lua는 단일 Redis 서버 기준이며 Redis Cluster 지원은 검증하지 않았습니다.

## 로컬 실행

필수: JDK 21, Docker/Compose. Gradle은 포함된 wrapper를 사용합니다.

```bash
git clone https://github.com/yjlee0235/live-session-gate.git
cd live-session-gate
docker compose up -d mysql redis
./gradlew bootRun
```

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

## API

| 메서드 | 경로 | 동작 |
|---|---|---|
| POST | `/v1/sessions` | `userId`, `contentId`, `deviceId`로 발급. 신규 201, 재사용 200, 한도 초과 409 |
| POST | `/v1/sessions/{id}/heartbeat` | TTL 연장. 선택 본문 `positionMs`는 응답에만 반영 |
| DELETE | `/v1/sessions/{id}` | 슬롯 반환 |
| GET | `/v1/contents/{id}` | 캐시를 통한 콘텐츠 메타 조회 |
| GET | `/v1/admin/stats` | 설정 플래그, DB 조회 수, 캐시 hit/miss, 발급 카운트 |
| GET / DELETE | `/v1/admin/sessions?userId=` | 활성 세션 조회 / 초기화 |
| POST | `/v1/admin/cache/invalidate?contentId=` | 해당 콘텐츠의 L1/L2 제거 |
| POST | `/v1/admin/cache/invalidate-all` | 콘텐츠 캐시 전체 제거 |
| POST | `/v1/admin/cache/prewarm?contentId=` | 콘텐츠 캐시 미리 적재 |
| GET | `/actuator/prometheus` | 메트릭 |

시드 계정: `user-limit-1`, `user-limit-2`, `user-limit-4` (한도 1/2/4). 콘텐츠: `live-kickoff` (LIVE), `vod-sample` (VOD).

선택 헤더 `Idempotency-Key`는 사용자별로 요청 콘텐츠·기기를 연결합니다. 키 유효기간 중 다른 요청 본문으로 재사용하면 409입니다. 같은 요청은 활성 세션을 재사용하고, 세션이 종료되거나 만료되면 새 세션을 발급합니다. 기본 세션 TTL은 30초, 키 유효기간은 5분입니다.

## 테스트와 CI

```bash
./gradlew --no-daemon build
```

통합 테스트에 Docker가 필요합니다. MySQL은 Testcontainers로 시작합니다. Redis 테스트는 Testcontainers 또는 별도로 시작한 임시 `redis-server`를 사용하며 기존 localhost Redis 데이터를 사용하지 않습니다.

주요 검증은 한도보다 많은 동시 요청, 기기 재사용, TTL 만료, 하트비트/종료, 멱등성 충돌·재시도, Redis 장애 응답, 캐시 미스 병합·무효화·pre-warm입니다. `naive` 테스트는 의도적으로 한도 초과를 재현합니다.

`main` push와 PR에서 GitHub Actions가 JDK 21 및 Docker 환경으로 같은 빌드를 실행합니다.

로컬 확인 결과와 조건은 [검증 기록](docs/verification.md)에 정리했습니다.

## 비교 실험

프로필을 바꿀 때 앱을 재시작합니다. 한 번에 한 조건만 변경합니다.

```bash
./gradlew bootRun                                             # Lua + 보호 캐시
./gradlew bootRun --args='--spring.profiles.active=limiter-naive'
./gradlew bootRun --args='--spring.profiles.active=cache-naive'  # Redis만, 고정 TTL
./gradlew bootRun --args='--spring.profiles.active=cache-protected'
```

개별 캐시 기법은 `APP_CACHE_L1_ENABLED`, `APP_CACHE_SINGLE_FLIGHT_ENABLED`, `APP_CACHE_TTL_JITTER_ENABLED`로 제어합니다. `VIRTUAL_THREADS=true`는 선택 사항입니다. 원본 조회의 인위 지연은 `app.cache.db-query-delay`로 조절합니다.

별도로 k6를 설치한 뒤 실행합니다.

```bash
mkdir -p metrics-raw
k6 run k6/session-limit-race.js
k6 run -e RATE=80 -e DURATION=15s k6/cache-stampede-spike.js
k6 run -e RATE=80 -e DURATION=15s -e PREWARM=true -e INVALIDATE=false k6/cache-stampede-spike.js
```

공통 환경 변수: `BASE_URL`, `CONTENT_ID`. 세션 실험: `USER_ID`, `LIMIT`, `VUS` (기본 한도 2, VU 20). 캐시 실험: `RATE`, `DURATION`, `PREWARM`, `INVALIDATE`.

세션 스크립트는 실행마다 새로운 기기·멱등성 키를 사용합니다. 캐시 스크립트의 `compact` 결과는 콘텐츠 요청만으로 p95/p99·RPS·에러율을 집계하고 준비 단계 이후 DB 조회 증가량을 기록합니다. 원자료 JSON은 `metrics-raw/`에 저장하며 다음 실행에서 같은 이름을 덮어쓰므로 비교 전에 별도 보관합니다.

측정값은 **로컬 부하 테스트**로만 해석합니다. 비교 시 커밋·기기·프로필·플래그·요청 수를 함께 기록하고, 워밍업 후 같은 조건을 3회 측정해 중앙값을 사용합니다. p95/p99 비교는 요청이 1,000건 이상일 때만 사용합니다. 아직 수행하지 않은 성능 비교 수치는 기재하지 않습니다.
