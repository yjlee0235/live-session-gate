import http from "k6/http";
import { check, fail, sleep } from "k6";

const BASE = __ENV.BASE_URL || "http://app:8080";
const READY = __ENV.PHASE === "ready";
const SESSION = __ENV.SCENARIO === "sessions";

export const options = READY
  ? { vus: 1, iterations: 1 }
  : { vus: 4, duration: __ENV.WARMUP || "10s", thresholds: { checks: ["rate==1"] } };

export default function () {
  if (READY) {
    const deadline = Date.now() + 120000;
    while (Date.now() < deadline) {
      const res = http.get(`${BASE}/actuator/health`, { timeout: "1s" });
      if (res.status === 200 && res.json().status === "UP") {
        const info = http.get(`${BASE}/`).json();
        if (info.limiter !== __ENV.EXPECTED_LIMITER ||
            String(info.cache.l1Enabled) !== __ENV.EXPECTED_PROTECTION ||
            String(info.cache.singleFlightEnabled) !== __ENV.EXPECTED_PROTECTION ||
            String(info.cache.ttlJitterEnabled) !== __ENV.EXPECTED_PROTECTION ||
            info.virtualThreads !== false) fail("앱 설정이 실험 조건과 다릅니다.");
        console.log("Verified app settings:", JSON.stringify(info));
        return;
      }
      sleep(0.5);
    }
    fail("앱 준비 대기 시간이 초과됐습니다.");
  }
  const content = http.get(`${BASE}/v1/contents/live-kickoff`);
  check(content, { "warmup content 200": (r) => r.status === 200 });
  if (SESSION) {
    const created = http.post(`${BASE}/v1/sessions`, JSON.stringify({
      userId: "user-limit-4", contentId: "live-kickoff", deviceId: `warm-${__VU}`,
    }), { headers: { "Content-Type": "application/json" } });
    check(created, { "warmup session granted": (r) => r.status === 200 || r.status === 201 });
    if (created.status === 200 || created.status === 201) {
      const id = created.json().sessionId;
      check(http.post(`${BASE}/v1/sessions/${id}/heartbeat`, null), { "warmup heartbeat 200": (r) => r.status === 200 });
      check(http.del(`${BASE}/v1/sessions/${id}`), { "warmup release 204": (r) => r.status === 204 });
    }
  }
  sleep(0.1);
}
