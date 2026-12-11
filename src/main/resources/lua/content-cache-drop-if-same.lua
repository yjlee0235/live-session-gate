-- 저장 직후 revision이 바뀌었으면, 방금 넣은 값만 지운다.
-- 그 사이에 다른 저장이 덮어썼으면 키가 다르므로 지우지 않는다.
-- KEYS[1] = 콘텐츠 키, ARGV[1] = 이 저장이 넣은 본문
if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('DEL', KEYS[1])
end
return 0
