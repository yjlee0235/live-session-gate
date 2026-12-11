# v2 Redis Cluster 검증 결과

[검증 인덱스로 돌아가기](../verification.md)

범위: Redis Cluster 해시태그 전환, 기본 operation, 레플리카 failover, 리샤딩입니다. v2는 제품 버전이 아니라 검증 라운드 구분입니다.

검증일: 2026-12-11 (Asia/Seoul). macOS arm64, Corretto JDK 21.0.13.1, Docker 29.7.2, Docker `redis:7.4` 이미지로 확인했습니다.

실행 명령은 아래입니다. Gradle 테스트 캐시를 재사용하지 않았습니다.

```bash
./gradlew test --rerun-tasks --no-daemon
```

전체 결과는 **57개 테스트 통과, 실패 0, 오류 0, 건너뜀 0**입니다. 테스트가 끝난 뒤 `lsg-rc-*` Redis 컨테이너는 남지 않았습니다.

## 검증 환경

| 구분 | 구성 |
|---|---|
| 기본 Cluster 테스트 | Redis 마스터 3대, 레플리카 없음 |
| HA Cluster 테스트 | Redis 마스터 3대, 레플리카 3대 |
| Cluster node timeout | 15초 |
| 테스트 클라이언트 command timeout | 1초 |
| 장애 주입 | manual failover, 마스터 컨테이너 kill, 슬롯 1개 리샤딩 |
| 리샤딩 키 조건 | 같은 슬롯에 세션 키와 더미 키 500개를 넣고 마이그레이션 |

테스트 코드는 아래에 있습니다.

- [RedisClusterCompatibilityTest](../../src/test/kotlin/com/livesessiongate/session/RedisClusterCompatibilityTest.kt)
- [RedisClusterHaCompatibilityTest](../../src/test/kotlin/com/livesessiongate/session/RedisClusterHaCompatibilityTest.kt)
- [RedisClusterInfrastructure](../../src/test/kotlin/com/livesessiongate/support/RedisClusterInfrastructure.kt)
- [ClusterCacheAppFixture](../../src/test/kotlin/com/livesessiongate/support/ClusterCacheAppFixture.kt)

## 기본 operation 검증

| 검증 | 결과 |
|---|---|
| 만료 세션 정리와 동시시청 한도 유지 | 통과 |
| `evict-lru`로 밀려난 세션 heartbeat `EVICTED` | 통과 |
| 슬롯이 다른 `sid` 인덱스 개별 삭제 | 통과 |
| heartbeat 성공 시 TTL 연장 | 통과 |
| release 성공 시 세션과 `sid` 인덱스 정리 | 통과 |
| prewarm 후 다른 인스턴스가 DB 없이 공유 캐시 조회 | 통과 |
| 멱등성 키 재시도와 다른 요청 충돌 구분 | 통과 |
| 캐시 개별/전체 무효화와 다른 인스턴스 L1 제거 | 통과 |
| 여러 인스턴스의 cold-cache 동시 조회 | 인스턴스마다 loader가 한 번씩 실행됨을 확인 |
| `}`, `{`가 들어간 `userId`의 hash-tag 처리 | 통과 |

cold-cache 동시 조회에서 loader는 2개 앱 인스턴스에서 각각 한 번씩 실행됐습니다. 현재 `single-flight`는 분산 락이 아니라 인스턴스 내부 요청만 합칩니다.

## 페일오버와 리샤딩 측정

`일시 오류`는 타임아웃, 연결 오류, 클러스터 redirection 같은 예외입니다. `논리 오류`는 존재하는 세션의 `NOT_FOUND`, 한도가 남았는데 `DENIED`처럼 잘못된 도메인 응답입니다.

| 시나리오 | operation | 시도 | 일시 오류 | 논리 오류 | 사후 상태 |
|---|---|---:|---:|---:|---|
| manual failover | heartbeat | 81 | 0 | 0 | 복구 후 `Ok` |
| manual failover | acquire/release | 62 | 0 | 0 | 정상 release |
| manual failover | cache invalidation publish | 95 | 0 | 측정하지 않음 | 최종 무효화 전파 확인 |
| 마스터 kill 후 자동 failover | heartbeat | 20 | 17 | 0 | 복구 후 `Ok` |
| 슬롯 리샤딩 | heartbeat | 33 | 16 | 0 | 리샤딩 후 `Ok` |

manual failover는 heartbeat/acquire/cache invalidation이 계속되는 동안 레플리카를 승격했습니다. 페일오버 후 heartbeat, release, 다른 인스턴스 L1 캐시 무효화, prewarm 값 조회가 모두 동작했습니다.

마스터 kill 테스트는 컨테이너를 강제 종료해 자동 페일오버를 기다렸습니다. 이 구간에서는 실제로 일시 오류가 발생했습니다. 새 마스터가 승격된 뒤에는 기존 세션 lookup과 heartbeat/release가 복구됐고, 종료했던 예전 마스터를 다시 시작하면 레플리카로 재합류하는 것도 확인했습니다.

리샤딩 테스트는 슬롯 소유자가 실제로 바뀌었는지 확인한 뒤, 새 슬롯 topology에서 acquire/heartbeat/release와 cache prewarm/조회가 동작하는지 확인했습니다. 리샤딩 중에는 일시 오류가 발생했습니다. 이번 실행에서는 논리 오류가 없었고 기존 세션도 리샤딩 후 `Ok`였지만, 이것만으로 온라인 리샤딩의 무중단·무손실을 보장한다고 해석하면 안 됩니다.

## hash-tag 경계 수정

기존 형태는 `userId`가 `}`로 시작하면 hash tag가 빈 문자열이 되어 사용자 키들이 서로 다른 슬롯에 들어갈 수 있었습니다.

```text
csl:user:{}broken:slots
csl:user:{}broken:devices
```

이 경우 같은 사용자 키를 다루는 Lua가 `CROSSSLOT` 계열 오류를 낼 수 있습니다. 이를 막기 위해 사용자 hash tag를 아래 형태로 바꿨습니다.

```text
csl:user:{u:userId}:...
```

`RedisKeys.kt`와 `acquire.lua`, `flush.lua`, `prune.lua`의 동적 키 생성을 함께 맞췄습니다. `}leading`, `a}b`, `{nested` 사용자의 acquire/heartbeat/release가 Redis Cluster에서 통과했습니다.

주의: 이 변경은 기존 `csl:user:{userId}` 형태의 활성 세션 키와 호환되지 않습니다. 세션 TTL이 짧아 영향 시간은 제한적이지만, 실제 운영 배포라면 활성 세션 유실 또는 재접속 정책을 먼저 정해야 합니다.

## 운영상 남는 한계

1. **비정상 failover에는 중단 구간이 있습니다.** 이번 로컬 테스트에서도 heartbeat 20회 중 17회가 일시 오류였습니다. 장애 감지 시간은 `cluster-node-timeout`과 네트워크 상태에 따라 달라집니다.
2. **Redis Cluster 복제는 비동기입니다.** 비정상 failover 직전의 쓰기는 유실될 수 있습니다. 이번 crash 테스트는 레플리카가 따라잡은 상태에서 검증했으므로, 유실 가능성까지 없앴다는 뜻은 아닙니다.
3. **온라인 리샤딩은 원자적이지 않습니다.** 슬롯 안의 모든 키가 한 번에 이동하지 않습니다. 엄격한 정합성이 필요하면 리샤딩 동안 트래픽을 줄이거나 draining/점검 시간이 필요합니다.
4. **Pub/Sub은 at-most-once입니다.** 구독이 끊겼다가 복구되면 L1 전체를 비우는 보정은 있지만, 연결이 유지된 채 메시지가 유실되는 경우까지 exactly-once로 보장하지는 않습니다.
5. **`single-flight`는 인스턴스 로컬입니다.** cold cache에서는 인스턴스 수만큼 MySQL 조회가 발생할 수 있습니다.
6. **세션 Lua와 `sidIndex` 쓰기는 분리되어 있습니다.** Lua 성공 직후 `sidIndex`를 쓰기 전의 짧은 간격에는 sessionId lookup이 없을 수 있습니다.
7. **운영 Redis command timeout이 명시되어 있지 않습니다.** 테스트 클라이언트는 1초를 사용했습니다. 운영에서는 `spring.data.redis.timeout` 같은 명시적 timeout을 정해야 장애 시 요청이 오래 붙잡히는 것을 줄일 수 있습니다.

## 결론

정상 상태의 Redis Cluster, 레플리카를 갖춘 manual failover, failover 후 복구, 리샤딩 후 topology 복구에서는 현재 구현이 동작합니다. 다만 비정상 failover와 온라인 리샤딩은 무중단이 아니며, Redis 복제 유실과 Pub/Sub 유실까지 없애주지는 않습니다. 운영에서는 명시적 timeout, 리샤딩 운영 절차, 분산 cold-cache 정책을 별도로 정해야 합니다.
