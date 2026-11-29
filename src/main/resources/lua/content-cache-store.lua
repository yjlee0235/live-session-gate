-- Do not resurrect an old snapshot after another instance invalidated the cache.
if redis.call('GET', KEYS[1]) ~= ARGV[1] then
    return 0
end
if ARGV[4] == 'true' then
    redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
end
return 1
