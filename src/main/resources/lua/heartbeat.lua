-- 세션 TTL을 연장하고 activity score를 지금으로 갱신한다.
-- KEYS[1] = csl:user:{u:userId}:session:{sessionId}
-- KEYS[2] = csl:user:{u:userId}:slots
-- KEYS[3] = csl:user:{u:userId}:devices
-- KEYS[4] = csl:user:{u:userId}:activity
-- KEYS[5] = csl:user:{u:userId}:evicted:{sessionId}
-- ARGV[1] = ttlMs
-- ARGV[2] = sessionId
-- ARGV[3] = userId
-- 반환: { status, sessionId, userId|reason, deviceId, contentId, expiryMs }

local sessionKey = KEYS[1]
local slots = KEYS[2]
local devices = KEYS[3]
local activity = KEYS[4]
local tomb = KEYS[5]
local ttlMs = tonumber(ARGV[1])
local sessionId = ARGV[2]
local userId = ARGV[3]

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

if redis.call('EXISTS', sessionKey) == 0 then
  if redis.call('EXISTS', tomb) == 1 then
    local reason = redis.call('HGET', tomb, 'reason') or 'EVICTED_LRU'
    return { 'EVICTED', sessionId, reason, '', '', '0' }
  end
  return { 'NOT_FOUND', sessionId, '', '', '', '0' }
end

local now = now_ms()
local expiry = now + ttlMs
local expiresAt = tonumber(redis.call('HGET', sessionKey, 'expiresAt') or '0')
if expiresAt <= now then
  local dev = redis.call('HGET', sessionKey, 'deviceId') or ''
  if dev ~= '' then
    local current = redis.call('HGET', devices, dev)
    if current == sessionId then
      redis.call('HDEL', devices, dev)
    end
  end
  redis.call('ZREM', slots, sessionId)
  redis.call('ZREM', activity, sessionId)
  redis.call('DEL', sessionKey)
  return { 'NOT_FOUND', sessionId, '', '', '', '0' }
end

local deviceId = redis.call('HGET', sessionKey, 'deviceId')
local contentId = redis.call('HGET', sessionKey, 'contentId')
redis.call('ZADD', slots, expiry, sessionId)
redis.call('ZADD', activity, now, sessionId)
redis.call('HSET', sessionKey, 'expiresAt', tostring(expiry))
redis.call('PEXPIRE', sessionKey, ttlMs)
redis.call('PEXPIRE', slots, ttlMs + 60000)
redis.call('PEXPIRE', devices, ttlMs + 60000)
redis.call('PEXPIRE', activity, ttlMs + 60000)
return { 'OK', sessionId, userId, deviceId, contentId, tostring(expiry) }
