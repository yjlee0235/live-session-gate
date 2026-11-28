-- 동시시청 슬롯을 원자적으로 검사하고 확보한다.
-- 만료분 정리 + 같은 deviceId 재사용 + 한도 검사 + 추가가 한 스크립트에서 끝난다.
--
-- KEYS[1] = csl:user:{userId}:slots    (zset, score=expiresAtMs)
-- KEYS[2] = csl:user:{userId}:devices  (hash, deviceId -> sessionId)
-- KEYS[3] = csl:session:{sessionId}    (hash, 신규 세션 메타)
-- ARGV[1] = nowMs
-- ARGV[2] = expiryMs
-- ARGV[3] = limit
-- ARGV[4] = sessionId
-- ARGV[5] = deviceId
-- ARGV[6] = contentId
-- ARGV[7] = userId
-- ARGV[8] = ttlMs
-- ARGV[9] = session key prefix (csl:session:)
--
-- 반환: { status, sessionId, activeCount, expiryMs }

local slots = KEYS[1]
local devices = KEYS[2]
local sessionKey = KEYS[3]
local now = tonumber(ARGV[1])
local expiry = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local sessionId = ARGV[4]
local deviceId = ARGV[5]
local contentId = ARGV[6]
local userId = ARGV[7]
local ttlMs = tonumber(ARGV[8])
local sessionPrefix = ARGV[9]

local expired = redis.call('ZRANGEBYSCORE', slots, '-inf', now)
for _, sid in ipairs(expired) do
  local metaKey = sessionPrefix .. sid
  local dev = redis.call('HGET', metaKey, 'deviceId')
  if dev then
    local current = redis.call('HGET', devices, dev)
    if current == sid then
      redis.call('HDEL', devices, dev)
    end
  end
  redis.call('DEL', metaKey)
end
redis.call('ZREMRANGEBYSCORE', slots, '-inf', now)

local existingSid = redis.call('HGET', devices, deviceId)
if existingSid then
  local existingKey = sessionPrefix .. existingSid
  if redis.call('EXISTS', existingKey) == 1 then
    redis.call('ZADD', slots, expiry, existingSid)
    redis.call('HSET', existingKey, 'expiresAt', expiry, 'contentId', contentId)
    redis.call('PEXPIRE', existingKey, ttlMs)
    redis.call('PEXPIRE', slots, ttlMs + 60000)
    redis.call('PEXPIRE', devices, ttlMs + 60000)
    local count = redis.call('ZCARD', slots)
    return { 'REUSED', existingSid, tostring(count), tostring(expiry) }
  else
    redis.call('HDEL', devices, deviceId)
  end
end

local count = redis.call('ZCARD', slots)
if count >= limit then
  return { 'DENIED', '', tostring(count), '0' }
end

redis.call('ZADD', slots, expiry, sessionId)
redis.call('HSET', devices, deviceId, sessionId)
redis.call('HSET', sessionKey,
  'userId', userId,
  'deviceId', deviceId,
  'contentId', contentId,
  'expiresAt', tostring(expiry))
redis.call('PEXPIRE', sessionKey, ttlMs)
redis.call('PEXPIRE', slots, ttlMs + 60000)
redis.call('PEXPIRE', devices, ttlMs + 60000)
return { 'GRANTED', sessionId, tostring(count + 1), tostring(expiry) }
