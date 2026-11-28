import http from "k6/http";
import { check, fail } from "k6";
import { Counter, Gauge, Rate, Trend } from "k6/metrics";

const BASE = __ENV.BASE_URL || "http://localhost:8080";
const CONTENT = __ENV.CONTENT_ID || "live-kickoff";
const RATE = parseInt(__ENV.RATE || "80", 10);
const DURATION = __ENV.DURATION || "10s";
const PREWARM = (__ENV.PREWARM || "false").toLowerCase() === "true";
const INVALIDATE = (__ENV.INVALIDATE || "true").toLowerCase() === "true";
const contentRequests = new Counter("content_requests");
const contentRequestFailed = new Rate("content_request_failed");
const contentRequestDuration = new Trend("content_request_duration", true);
const contentRequestStartedAt = new Gauge("content_request_started_at_ms");
const contentRequestFinishedAt = new Gauge("content_request_finished_at_ms");
const dbQueriesDuringTest = new Gauge("content_db_queries_during_test");

export const options = {
  summaryTrendStats: ["avg", "min", "med", "max", "p(95)", "p(99)"],
  scenarios: {
    spike: {
      executor: "constant-arrival-rate",
      rate: RATE,
      timeUnit: "1s",
      duration: DURATION,
      preAllocatedVUs: Math.max(20, Math.ceil(RATE / 2)),
      maxVUs: Math.max(50, RATE),
    },
  },
  thresholds: {
    content_request_failed: ["rate==0"],
    checks: ["rate==1"],
    dropped_iterations: ["count==0"],
  },
};

function parseStats(res) {
  if (res.status !== 200) {
    fail(`관리 통계 조회 실패: HTTP ${res.status}`);
  }
  let stats;
  try {
    stats = res.json();
  } catch (e) {
    fail("관리 통계 응답이 JSON이 아닙니다.");
  }
  if (typeof stats.dbQueries !== "number") {
    fail("관리 통계에 dbQueries가 없습니다.");
  }
  return stats;
}

function prepareCache(action) {
  const res = http.post(`${BASE}/v1/admin/cache/${action}?contentId=${encodeURIComponent(CONTENT)}`, null);
  if (res.status < 200 || res.status >= 300) {
    fail(`캐시 ${action} 실패: HTTP ${res.status}`);
  }
}

export function setup() {
  if (PREWARM) {
    prepareCache("prewarm");
  }
  if (INVALIDATE) {
    // 동시에 만료된 것처럼 캐시를 비운 뒤 바로 스파이크를 시작한다.
    prepareCache("invalidate");
  }
  // 준비 단계에서 발생한 DB 조회는 부하 구간의 조회 수에 포함하지 않는다.
  const before = parseStats(http.get(`${BASE}/v1/admin/stats`));
  return {
    statsBefore: before,
    cache: before.cache || {},
  };
}

export default function () {
  contentRequestStartedAt.add(Date.now());
  const res = http.get(`${BASE}/v1/contents/${encodeURIComponent(CONTENT)}`, {
    tags: { name: "GET /v1/contents/{id}" },
  });
  contentRequestFinishedAt.add(Date.now());
  contentRequests.add(1);
  contentRequestFailed.add(res.status !== 200);
  contentRequestDuration.add(res.timings.duration);
  check(res, { "콘텐츠 메타 200": (r) => r.status === 200 });
}

export function teardown(data) {
  const after = parseStats(http.get(`${BASE}/v1/admin/stats`));
  const dbQueryDelta = after.dbQueries - data.statsBefore.dbQueries;
  dbQueriesDuringTest.add(dbQueryDelta);
  const report = {
    scenario: "cache-stampede-spike",
    environment: "local load test",
    contentId: CONTENT,
    rate: RATE,
    duration: DURATION,
    prewarm: PREWARM,
    invalidateBeforeSpike: INVALIDATE,
    cacheFlags: after.cache || data.cache,
    dbQueriesDuringTest: dbQueryDelta,
    dbQueriesTotal: after.dbQueries,
    l1Hits: after.l1Hits - data.statsBefore.l1Hits,
    l1Misses: after.l1Misses - data.statsBefore.l1Misses,
    l2Hits: after.l2Hits - data.statsBefore.l2Hits,
    l2Misses: after.l2Misses - data.statsBefore.l2Misses,
  };
  console.log("\n========== 캐시 스탬피드 스파이크 결과 (로컬 부하 테스트) ==========");
  console.log(JSON.stringify(report, null, 2));
  console.log("p95/p99/RPS/에러율은 콘텐츠 요청만 집계한 k6 latency summary를 사용하세요.");
  console.log("README 표에는 이 값과 k6 요약을 실측 후에만 채우세요. 숫자를 추정하지 마세요.");
  console.log("==================================================================\n");
}

export function handleSummary(data) {
  const duration = data.metrics.content_request_duration || {};
  const values = duration.values || {};
  const reqs = (data.metrics.content_requests && data.metrics.content_requests.values) || {};
  const failed = (data.metrics.content_request_failed && data.metrics.content_request_failed.values) || {};
  const started = data.metrics.content_request_started_at_ms;
  const finished = data.metrics.content_request_finished_at_ms;
  const workloadDurationMs = started && finished ? finished.values.max - started.values.min : 0;
  const dbQueries = data.metrics.content_db_queries_during_test;
  const compact = {
    environment: "local load test",
    p95_ms: values["p(95)"],
    p99_ms: values["p(99)"],
    rps: workloadDurationMs > 0 ? (reqs.count || 0) / (workloadDurationMs / 1000) : null,
    workload_duration_ms: workloadDurationMs,
    error_rate: failed.rate,
    request_count: reqs.count,
    dropped_iterations: data.metrics.dropped_iterations?.values.count || 0,
    db_queries_during_test: dbQueries ? dbQueries.values.value : null,
  };
  console.log("k6 latency summary:", JSON.stringify(compact, null, 2));
  return {
    stdout: JSON.stringify(compact, null, 2) + "\n",
    "metrics-raw/cache-stampede-spike-summary.json": JSON.stringify({ compact, raw: data }, null, 2),
  };
}
