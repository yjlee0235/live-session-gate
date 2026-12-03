-- 슬롯을 즉시 반환한다. 사용자 키는 KEYS로만 받는다.
-- KEYS[1] = session
-- KEYS[2] = slots
-- KEYS[3] = devices
-- KEYS[4] = activity
-- KEYS[5] = tombstone
-- ARGV[1] = sessionId
-- ARGV[2] = userId
-- 반환: { status, sessionId, userId }

local sessionKey = KEYS[1]
local slots = KEYS[2]
local devices = KEYS[3]
local activity = KEYS[4]
local tomb = KEYS[5]
local sessionId = ARGV[1]
local userId = ARGV[2]

if redis.call('EXISTS', sessionKey) == 0 then
  if redis.call('EXISTS', tomb) == 1 then
    return { 'ALREADY_CLOSED', sessionId, userId }
  end
  return { 'NOT_FOUND', sessionId, '' }
end

local deviceId = redis.call('HGET', sessionKey, 'deviceId') or ''
if deviceId ~= '' then
  local current = redis.call('HGET', devices, deviceId)
  if current == sessionId then
    redis.call('HDEL', devices, deviceId)
  end
end
redis.call('ZREM', slots, sessionId)
redis.call('ZREM', activity, sessionId)
redis.call('DEL', sessionKey)
return { 'RELEASED', sessionId, userId }
