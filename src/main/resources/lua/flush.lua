-- 한 사용자의 세션 키를 원자적으로 비운다.
-- csl:sid 인덱스 삭제는 Java 후처리다.
-- KEYS[1] = slots
-- KEYS[2] = devices
-- KEYS[3] = activity
-- ARGV[1] = userId
-- 반환: 지운 sessionId 배열

local slots = KEYS[1]
local devices = KEYS[2]
local activity = KEYS[3]
local userId = ARGV[1]
local ids = redis.call('ZRANGE', slots, 0, -1)
for _, sid in ipairs(ids) do
  redis.call('DEL', 'csl:user:{u:' .. userId .. '}:session:' .. sid)
  redis.call('DEL', 'csl:user:{u:' .. userId .. '}:evicted:' .. sid)
end
redis.call('DEL', slots, devices, activity)
return ids
