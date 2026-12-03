import http from "k6/http";
import { check, fail } from "k6";
import { Counter, Trend } from "k6/metrics";

const ORIGIN = __ENV.ORIGIN_URL || "http://localhost:8080";
const BASE = __ENV.BASE_URL || "http://localhost:8081";
const CONTENT = __ENV.CONTENT_ID || "live-kickoff";
const RATE = parseInt(__ENV.RATE || "80", 10);
const DURATION = __ENV.DURATION || "15s";

const requests = new Counter("content_requests");
const latency = new Trend("content_request_duration", true);

export const options = {
  summaryTrendStats: ["avg", "med", "p(95)", "p(99)"],
  scenarios: {
    readB: {
      executor: "constant-arrival-rate",
      rate: RATE,
      timeUnit: "1s",
      duration: DURATION,
      preAllocatedVUs: Math.max(20, Math.ceil(RATE / 2)),
      maxVUs: Math.max(50, RATE),
    },
  },
  thresholds: {
    checks: ["rate==1"],
    dropped_iterations: ["count==0"],
  },
};

function stats(base) {
  const res = http.get(`${base}/v1/admin/stats`);
  if (res.status !== 200) {
    fail(`통계 조회 실패: HTTP ${res.status}`);
  }
  return res.json();
}

export function setup() {
  http.get(`${ORIGIN}/v1/contents/${CONTENT}`);
  http.get(`${BASE}/v1/contents/${CONTENT}`);
  const before = stats(BASE);
  const invalidated = http.post(`${ORIGIN}/v1/admin/cache/invalidate?contentId=${encodeURIComponent(CONTENT)}`);
  if (invalidated.status !== 200) {
    fail(`무효화 실패: HTTP ${invalidated.status}`);
  }
  return { dbQueries: before.dbQueries, l1Misses: before.l1Misses };
}

export default function () {
  const res = http.get(`${BASE}/v1/contents/${CONTENT}`, { tags: { name: "GET /v1/contents" } });
  requests.add(1);
  latency.add(res.timings.duration);
  check(res, { "콘텐츠 조회 200": (r) => r.status === 200 });
}

export function teardown(data) {
  const after = stats(BASE);
  console.log(JSON.stringify({
    dbQueriesDelta: after.dbQueries - data.dbQueries,
    l1MissesDelta: after.l1Misses - data.l1Misses,
    l1Hits: after.l1Hits,
    l1Misses: after.l1Misses,
  }));
}
