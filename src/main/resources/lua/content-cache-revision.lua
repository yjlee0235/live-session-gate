-- A random initial token avoids reusing a pre-reset revision after Redis loses data.
local revision = redis.call('GET', KEYS[1])
if not revision then
    revision = ARGV[1]
    redis.call('SET', KEYS[1], revision)
end
return revision
