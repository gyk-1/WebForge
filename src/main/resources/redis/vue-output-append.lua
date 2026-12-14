-- One hash contains both metadata and a contiguous range of numbered UTF-8 chunks.
local key = KEYS[1]
if redis.call('HEXISTS', key, 'done') == 1 then return 0 end
local seq = redis.call('HINCRBY', key, 'seq', 1)
local first = tonumber(redis.call('HGET', key, 'first') or '1')
local size = tonumber(redis.call('HGET', key, 'bytes') or '0') + #ARGV[1]
local reset = ARGV[2] == '1'
redis.call('HSET', key, tostring(seq), ARGV[1])
while first < seq and (reset or seq - first + 1 > tonumber(ARGV[3]) or size > tonumber(ARGV[4])) do
    local field = tostring(first)
    size = size - #redis.call('HGET', key, field)
    redis.call('HDEL', key, field)
    first = first + 1
end
if reset then redis.call('HSET', key, 'reset', tostring(seq)) end
redis.call('HMSET', key, 'first', tostring(first), 'bytes', tostring(size))
redis.call('EXPIRE', key, ARGV[5])
return seq
