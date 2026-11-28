-- 슬롯을 즉시 반환한다.
-- KEYS[1] = csl:session:{sessionId}
-- ARGV[1] = sessionId
-- ARGV[2] = user prefix (csl:user:)
-- ARGV[3] = slots suffix (:slots)
-- ARGV[4] = devices suffix (:devices)
-- 반환: { status, sessionId, userId }

local sessionKey = KEYS[1]
local sessionId = ARGV[1]
local userPrefix = ARGV[2]
local slotsSuffix = ARGV[3]
local devicesSuffix = ARGV[4]

if redis.call('EXISTS', sessionKey) == 0 then
  return { 'NOT_FOUND', sessionId, '' }
end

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
return { 'RELEASED', sessionId, userId }
