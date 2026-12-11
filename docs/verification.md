# 검증 기록 인덱스

검증 문서는 라운드별 상세 문서와 이 인덱스로 나눕니다. `v1`, `v2`는 제품 버전이 아니라 검증 라운드 구분입니다. 새 검증을 추가할 때는 같은 표에 행을 넣고, 상세 문서는 `docs/validation/`에 같은 구조로 추가합니다.

| 라운드 | 날짜 | 범위 | 실행 | 결과 | 상세 |
|---|---|---|---|---|---|
| v1 | 2026-11-28 ~ 2026-11-29 | 단일 Redis, 로컬 API, k6 부하, Redis Pub/Sub L1 무효화 | `./gradlew --no-daemon build`, k6 | 2026-11-29 기준 테스트 36개 통과, 실패·오류·건너뜀 0 | [v1 로컬/단일 Redis 검증 기록](validation/v1-local-validation.md) |
| v2 | 2026-12-11 | Redis Cluster 해시태그, 기본 operation, 레플리카 failover, 마스터 kill, 리샤딩 | `./gradlew test --rerun-tasks --no-daemon` | 테스트 57개 통과, 실패·오류·건너뜀 0 | [v2 Redis Cluster 검증 결과](validation/v2-redis-cluster-validation.md) |

## 라운드 요약

### v1 로컬/단일 Redis

단일 Redis와 MySQL Testcontainers, Compose 기반 k6 부하, Pub/Sub L1 무효화를 확인했습니다. 세션 한도 레이스와 캐시 스탬피드 방어는 로컬 기준으로 동작했지만, Redis Cluster는 이 라운드에서 검증하지 않았습니다.

### v2 Redis Cluster

Redis 7.4 Cluster에서 세션과 캐시 operation을 확인했습니다. 마스터 3대 Cluster와 마스터 3대+레플리카 3대 HA Cluster를 사용했습니다. manual failover 후 복구는 확인됐지만, 마스터 비정상 종료와 온라인 리샤딩 중에는 일시 오류가 발생했습니다.

## 문서 구조 규칙

상세 문서는 가능하면 아래 순서를 따릅니다.

1. 검증일과 환경
2. 실행 명령과 전체 결과
3. 검증 범위
4. 시나리오별 측정표
5. 발견과 수정
6. 남은 한계
7. 결론

수치는 실행 때마다 달라질 수 있으므로, 상세 문서에는 해당 실행의 측정값과 조건을 함께 남깁니다. 특히 failover와 리샤딩의 일시 오류 횟수는 절대적인 성능 수치가 아니라 해당 로컬 실행의 관측값입니다.
