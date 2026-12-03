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
const evictedHeartbeat = new Counter("sessions_evicted_heartbeat");
const errors = new Counter("sessions_errors");
const active = new Gauge("sessions_active");
const overLimit = new Gauge("sessions_over_limit");

export const options = {
  thresholds: {
    sessions_errors: ["count==0"],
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
  const info = http.get(`${BASE}/`);
  if (info.status !== 200) {
    fail(`앱 설정 조회 실패: HTTP ${info.status}`);
  }
  if (info.json("fullLimitPolicy") !== "evict-lru") {
    fail("app.session.full-limit-policy=evict-lru 로 앱을 띄운 뒤 실행한다.");
  }
  const flushed = http.del(`${BASE}/v1/admin/sessions?userId=${encodeURIComponent(USER)}`);
  if (flushed.status !== 204 && flushed.status !== 200) {
    fail(`세션 초기화 실패: HTTP ${flushed.status}`);
  }
  return { runId: `${Date.now()}-${Math.random().toString(36).slice(2)}` };
}

export default function (data) {
  const deviceId = `device-${data.runId}-${__VU}`;
  const res = http.post(
    `${BASE}/v1/sessions`,
    JSON.stringify({ userId: USER, contentId: CONTENT, deviceId }),
    {
      headers: { "Content-Type": "application/json" },
      responseCallback: http.expectedStatuses(200, 201, 409),
    },
  );
  if (res.status === 201 || res.status === 200) {
    granted.add(1);
    const evicted = res.json("evictedSessionId");
    if (evicted) {
      const beat = http.post(
        `${BASE}/v1/sessions/${evicted}/heartbeat`,
        JSON.stringify({ positionMs: 0 }),
        {
          headers: { "Content-Type": "application/json" },
          responseCallback: http.expectedStatuses(200, 410, 404),
        },
      );
      if (beat.status === 410 && beat.json("code") === "SESSION_EVICTED") {
        evictedHeartbeat.add(1);
      }
    }
  } else if (res.status === 409) {
    denied.add(1);
  } else {
    errors.add(1);
  }
  check(res, { "발급은 201 또는 200": (r) => r.status === 201 || r.status === 200 });
}

export function teardown() {
  const listed = http.get(`${BASE}/v1/admin/sessions?userId=${encodeURIComponent(USER)}`);
  if (listed.status !== 200) {
    fail(`활성 세션 조회 실패: HTTP ${listed.status}`);
  }
  const body = listed.json();
  active.add(body.activeCount);
  overLimit.add(body.overLimit ? 1 : 0);
  console.log(JSON.stringify({
    limit: LIMIT,
    activeCount: body.activeCount,
    overLimit: body.overLimit,
  }));
}
