-- 동시시청 슬롯을 원자적으로 검사하고 확보한다.
-- 만료 정리, 같은 deviceId 재사용, 한도 검사, evict-lru, 발급이 한 스크립트에서 끝난다.
-- slots score는 expiresAtMs, activity score는 last-active ms이다. 둘을 섞어 퇴출하지 않는다.
--
-- KEYS[1] = csl:user:{u:userId}:slots
-- KEYS[2] = csl:user:{u:userId}:devices
-- KEYS[3] = csl:user:{u:userId}:activity
-- KEYS[4] = csl:user:{u:userId}:session:{sessionId}
-- ARGV[1] = ttlMs
-- ARGV[2] = limit
-- ARGV[3] = sessionId
-- ARGV[4] = deviceId
-- ARGV[5] = contentId
-- ARGV[6] = userId
-- ARGV[7] = policy (reject | evict-lru)
--
-- 만료된 세션 키는 같은 hash tag 안에서 조립한다.
-- Redis 7.4 Cluster는 그 키가 KEYS와 같은 슬롯이면 허용한다. 슬롯이 다르면 거절한다.
-- 반환: { status, sessionId, activeCount, expiryMs, evictedSessionId, evictedDeviceId }

local slots = KEYS[1]
local devices = KEYS[2]
local activity = KEYS[3]
local newSessionKey = KEYS[4]
local ttlMs = tonumber(ARGV[1])
local limit = tonumber(ARGV[2])
local sessionId = ARGV[3]
local deviceId = ARGV[4]
local contentId = ARGV[5]
local userId = ARGV[6]
local policy = ARGV[7]

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

local function session_key(sid)
  return 'csl:user:{u:' .. userId .. '}:session:' .. sid
end

local function drop_member(sid, writeTombstone)
  local metaKey = session_key(sid)
  local dev = redis.call('HGET', metaKey, 'deviceId')
  if dev then
    local current = redis.call('HGET', devices, dev)
    if current == sid then
      redis.call('HDEL', devices, dev)
    end
  end
  redis.call('DEL', metaKey)
  redis.call('ZREM', slots, sid)
  redis.call('ZREM', activity, sid)
  if writeTombstone then
    local tomb = 'csl:user:{u:' .. userId .. '}:evicted:' .. sid
    redis.call('HSET', tomb, 'reason', 'EVICTED_LRU', 'userId', userId, 'deviceId', dev or '')
    redis.call('PEXPIRE', tomb, ttlMs * 3)
  end
  return dev or ''
end

local function touch_indexes()
  redis.call('PEXPIRE', slots, ttlMs + 60000)
  redis.call('PEXPIRE', devices, ttlMs + 60000)
  redis.call('PEXPIRE', activity, ttlMs + 60000)
end

local now = now_ms()
local expiry = now + ttlMs

local expired = redis.call('ZRANGEBYSCORE', slots, '-inf', now)
for _, sid in ipairs(expired) do
  drop_member(sid, false)
end
redis.call('ZREMRANGEBYSCORE', slots, '-inf', now)

local existingSid = redis.call('HGET', devices, deviceId)
if existingSid then
  local existingKey = session_key(existingSid)
  if redis.call('EXISTS', existingKey) == 1 then
    redis.call('ZADD', slots, expiry, existingSid)
    redis.call('ZADD', activity, now, existingSid)
    redis.call('HSET', existingKey, 'expiresAt', tostring(expiry), 'contentId', contentId)
    redis.call('PEXPIRE', existingKey, ttlMs)
    touch_indexes()
    local count = redis.call('ZCARD', slots)
    return { 'REUSED', existingSid, tostring(count), tostring(expiry), '', '' }
  else
    redis.call('HDEL', devices, deviceId)
    redis.call('ZREM', activity, existingSid)
  end
end

local count = redis.call('ZCARD', slots)
local evictedSid = ''
local evictedDev = ''
if count >= limit then
  if policy ~= 'evict-lru' then
    return { 'DENIED', '', tostring(count), '0', '', '' }
  end
  local victim = redis.call('ZRANGE', activity, 0, 0)
  if victim[1] == nil then
    return { 'DENIED', '', tostring(count), '0', '', '' }
  end
  evictedSid = victim[1]
  evictedDev = drop_member(evictedSid, true)
end

redis.call('ZADD', slots, expiry, sessionId)
redis.call('ZADD', activity, now, sessionId)
redis.call('HSET', devices, deviceId, sessionId)
redis.call('HSET', newSessionKey,
  'userId', userId,
  'deviceId', deviceId,
  'contentId', contentId,
  'expiresAt', tostring(expiry))
redis.call('PEXPIRE', newSessionKey, ttlMs)
touch_indexes()
local status = 'GRANTED'
if evictedSid ~= '' then
  status = 'GRANTED_EVICT'
end
return { status, sessionId, tostring(redis.call('ZCARD', slots)), tostring(expiry), evictedSid, evictedDev }
