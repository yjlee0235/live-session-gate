-- Revision change, shared deletion and notification form one atomic operation.
redis.call('SET', KEYS[1], ARGV[1])
if ARGV[4] == 'all' then
    -- Small local experiment only: KEYS blocks Redis while scanning this namespace.
    local keys = redis.call('KEYS', ARGV[5])
    for _, key in ipairs(keys) do
        redis.call('DEL', key)
    end
else
    redis.call('DEL', KEYS[2])
end
-- ARGV[6]이 false이면 구독자에 알리지 않는다. 생략하면 발행한다.
if ARGV[6] == nil or ARGV[6] == '' or ARGV[6] == 'true' then
    redis.call('PUBLISH', ARGV[2], ARGV[3])
end
return 1
