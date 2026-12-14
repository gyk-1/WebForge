if ARGV[1] == 'release' then
    if redis.call('GET', KEYS[1]) == ARGV[2] then return redis.call('DEL', KEYS[1]) end
    return 0
end
for i, key in ipairs(KEYS) do
    if redis.call('SET', key, ARGV[2], 'NX', 'PX', ARGV[3]) then return i end
end
return 0
