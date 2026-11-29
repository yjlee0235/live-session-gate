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
redis.call('PUBLISH', ARGV[2], ARGV[3])
return 1
