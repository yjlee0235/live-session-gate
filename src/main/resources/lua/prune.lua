-- 만료 슬롯을 Redis TIME 기준으로 원자적으로 정리한다.
-- csl:sid 인덱스는 슬롯이 다를 수 있으므로 반환 목록을 Java가 지운다.
-- KEYS[1] = slots
-- KEYS[2] = devices
-- KEYS[3] = activity
-- ARGV[1] = userId
-- 반환: 만료 sessionId 배열

local slots = KEYS[1]
local devices = KEYS[2]
local activity = KEYS[3]
local userId = ARGV[1]

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

local function session_key(sid)
  return 'csl:user:{u:' .. userId .. '}:session:' .. sid
end

local now = now_ms()
local expired = redis.call('ZRANGEBYSCORE', slots, '-inf', now)
for _, sid in ipairs(expired) do
  local metaKey = session_key(sid)
  local dev = redis.call('HGET', metaKey, 'deviceId')
  if dev then
    local current = redis.call('HGET', devices, dev)
    if current == sid then
      redis.call('HDEL', devices, dev)
    end
  end
  redis.call('DEL', metaKey)
  redis.call('ZREM', activity, sid)
end
redis.call('ZREMRANGEBYSCORE', slots, '-inf', now)
return expired
