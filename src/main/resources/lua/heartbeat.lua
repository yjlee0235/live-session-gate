-- 세션 TTL을 연장한다. 없거나 이미 만료면 NOT_FOUND.
-- KEYS[1] = csl:session:{sessionId}
-- ARGV[1] = nowMs
-- ARGV[2] = expiryMs
-- ARGV[3] = ttlMs
-- ARGV[4] = sessionId
-- ARGV[5] = session key prefix
-- ARGV[6] = slots key prefix (csl:user:)
-- ARGV[7] = slots key suffix (:slots)
-- ARGV[8] = devices key suffix (:devices)
-- 반환: { status, sessionId, userId, deviceId, contentId, expiryMs }

local sessionKey = KEYS[1]
local now = tonumber(ARGV[1])
local expiry = tonumber(ARGV[2])
local ttlMs = tonumber(ARGV[3])
local sessionId = ARGV[4]
local sessionPrefix = ARGV[5]
local userPrefix = ARGV[6]
local slotsSuffix = ARGV[7]
local devicesSuffix = ARGV[8]

if redis.call('EXISTS', sessionKey) == 0 then
  return { 'NOT_FOUND', sessionId, '', '', '', '0' }
end

local expiresAt = tonumber(redis.call('HGET', sessionKey, 'expiresAt') or '0')
if expiresAt <= now then
  local userId = redis.call('HGET', sessionKey, 'userId') or ''
  local deviceId = redis.call('HGET', sessionKey, 'deviceId') or ''
  if userId ~= '' then
    redis.call('ZREM', userPrefix .. userId .. slotsSuffix, sessionId)
    if deviceId ~= '' then
      local devices = userPrefix .. userId .. devicesSuffix
      local current = redis.call('HGET', devices, deviceId)
      if current == sessionId then
        redis.call('HDEL', devices, deviceId)
      end
    end
  end
  redis.call('DEL', sessionKey)
  return { 'NOT_FOUND', sessionId, '', '', '', '0' }
end

local userId = redis.call('HGET', sessionKey, 'userId')
local deviceId = redis.call('HGET', sessionKey, 'deviceId')
local contentId = redis.call('HGET', sessionKey, 'contentId')
local slots = userPrefix .. userId .. slotsSuffix
local devices = userPrefix .. userId .. devicesSuffix

redis.call('ZADD', slots, expiry, sessionId)
redis.call('HSET', sessionKey, 'expiresAt', tostring(expiry))
redis.call('PEXPIRE', sessionKey, ttlMs)
redis.call('PEXPIRE', slots, ttlMs + 60000)
redis.call('PEXPIRE', devices, ttlMs + 60000)
return { 'OK', sessionId, userId, deviceId, contentId, tostring(expiry) }
