-- Validate ownership before renewing a reader slot. Its TTL also recovers crashed readers.
if redis.call('GET', KEYS[2]) ~= ARGV[1] then return {'lost'} end
if redis.call('PTTL', KEYS[2]) < tonumber(ARGV[4]) / 2 then
    redis.call('PEXPIRE', KEYS[2], ARGV[4])
end
local meta = redis.call('HMGET', KEYS[1], 'seq', 'first', 'reset', 'done')
local seq = tonumber(meta[1] or '0')
local first = tonumber(meta[2] or '1')
local reset = tonumber(meta[3] or '0')
local cursor = tonumber(ARGV[2])
local initial = ARGV[3] == '1'
if meta[4] and (initial or cursor == seq) then return {'done'} end
if not initial and cursor == seq then return {'idle'} end
local snapshot = (initial and cursor <= 0) or cursor < first - 1 or cursor > seq or cursor < reset
local start = snapshot and first or cursor + 1
local fields = {}
for i = start, seq do fields[#fields + 1] = tostring(i) end
local text = ''
if #fields > 0 then
    text = table.concat(redis.call('HMGET', KEYS[1], unpack(fields)))
end
return {snapshot and 'snapshot' or 'chunk', tostring(seq), text,
        snapshot and (first > 1 or reset > 0) and '1' or '0'}
