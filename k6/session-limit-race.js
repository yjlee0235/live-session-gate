import http from "k6/http";
import { check, fail } from "k6";
import { Counter, Gauge } from "k6/metrics";

const BASE = __ENV.BASE_URL || "http://localhost:8080";
const USER = __ENV.USER_ID || "user-limit-2";
const CONTENT = __ENV.CONTENT_ID || "live-kickoff";
const LIMIT = parseInt(__ENV.LIMIT || "2", 10);
const VUS = parseInt(__ENV.VUS || "20", 10);

const granted = new Counter("sessions_granted");
const denied = new Counter("sessions_denied");
const errors = new Counter("sessions_errors");
const active = new Gauge("sessions_active");
const overLimit = new Gauge("sessions_over_limit");
const luaViolations = new Gauge("lua_over_limit_violations");

export const options = {
  thresholds: {
    sessions_errors: ["count==0"],
    lua_over_limit_violations: ["value==0"],
    checks: ["rate==1"],
    dropped_iterations: ["count==0"],
  },
  scenarios: {
    race: {
      executor: "per-vu-iterations",
      vus: VUS,
      iterations: 1,
      maxDuration: "30s",
    },
  },
};

export function setup() {
  const flushed = http.del(`${BASE}/v1/admin/sessions?userId=${encodeURIComponent(USER)}`);
  if (flushed.status !== 204 && flushed.status !== 200) {
    fail(`세션 초기화 실패: HTTP ${flushed.status}`);
  }
  const info = http.get(`${BASE}/`);
  if (info.status !== 200) {
    fail(`앱 설정 조회 실패: HTTP ${info.status}`);
  }
  let limiter;
  try {
    limiter = JSON.parse(info.body).limiter;
  } catch (e) {
    fail("앱 설정 응답이 JSON이 아닙니다.");
  }
  const runId = `${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return { limiter, runId };
}

export default function (data) {
  errors.add(0);
  const deviceId = `device-${data.runId}-${__VU}-${__ITER}`;
  const res = http.post(
    `${BASE}/v1/sessions`,
    JSON.stringify({
      userId: USER,
      contentId: CONTENT,
      deviceId,
    }),
    {
      headers: {
        "Content-Type": "application/json",
        "Idempotency-Key": `${USER}-${data.runId}-${__VU}-${__ITER}`,
      },
      tags: { name: "POST /v1/sessions" },
      responseCallback: http.expectedStatuses(200, 201, 409),
    },
  );
  if (res.status === 201 || res.status === 200) {
    granted.add(1);
  } else if (res.status === 409 && res.json().code === "CONCURRENT_LIMIT_EXCEEDED") {
    denied.add(1);
  } else {
    errors.add(1);
  }
  check(res, {
    "세션 발급 응답이 201/200/409 이다": (r) => r.status === 201 || r.status === 200 || r.status === 409,
  });
}

export function teardown(data) {
  const listed = http.get(`${BASE}/v1/admin/sessions?userId=${encodeURIComponent(USER)}`);
  if (listed.status !== 200) {
    fail(`활성 세션 조회 실패: HTTP ${listed.status}`);
  }
  const body = listed.json();
  const activeCount = body.activeCount;
  const overLimitViolations = Math.max(0, activeCount - LIMIT);
  if (body.limit !== LIMIT) fail("설정한 계정 한도와 실제 한도가 다릅니다.");
  active.add(activeCount);
  overLimit.add(overLimitViolations);
  luaViolations.add(data.limiter === "lua" ? overLimitViolations : 0);
  const report = {
    scenario: "session-limit-race",
    environment: "local load test",
    limiter: (data && data.limiter) || "unknown",
    runId: data.runId,
    userId: USER,
    limit: LIMIT,
    vus: VUS,
    activeCount,
    overLimit: body.overLimit,
    overLimitViolations,
  };
  console.log("\n========== 동시시청 한도 레이스 결과 (로컬 부하 테스트) ==========");
  console.log(JSON.stringify(report, null, 2));
  console.log("README 표의 '한도 초과 발급 수'에 overLimitViolations 값을 그대로 옮겨 적으세요.");
  console.log("================================================================\n");
}

export function handleSummary(data) {
  const count = (name) => data.metrics[name]?.values.count || 0;
  const compact = {
    granted: count("sessions_granted"),
    denied: count("sessions_denied"),
    errors: count("sessions_errors"),
    active: data.metrics.sessions_active?.values.value ?? null,
    over_limit: data.metrics.sessions_over_limit?.values.value ?? null,
    dropped_iterations: count("dropped_iterations"),
  };
  return {
    stdout: JSON.stringify(compact, null, 2) + "\n",
    "metrics-raw/session-limit-race-summary.json": JSON.stringify({ compact, raw: data }, null, 2),
  };
}
