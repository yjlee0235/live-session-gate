-- Bind an idempotency key to one request, without caching an expiring session response.
-- KEYS[1] = idempotency key, ARGV[1] = request fingerprint, ARGV[2] = TTL in ms.
local existing = redis.call('GET', KEYS[1])
if existing then
  if existing == ARGV[1] then return 1 end
  return 0
end
redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
return 1
