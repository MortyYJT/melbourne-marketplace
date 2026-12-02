local t = redis.call('TIME')
local now = tonumber(t[1]) + tonumber(t[2]) / 1000000
local tokens = {}
local wait = 0
for i, key in ipairs(KEYS) do
    local rate = tonumber(ARGV[i * 2 - 1])
    local capacity = tonumber(ARGV[i * 2])
    local old = redis.call('HMGET', key, 'tokens', 'at')
    tokens[i] = math.min(capacity, tonumber(old[1] or capacity) + math.max(0, now - tonumber(old[2] or now)) * rate)
    if tokens[i] < 1 then wait = math.max(wait, math.ceil((1 - tokens[i]) / rate)) end
end
for i, key in ipairs(KEYS) do
    local rate = tonumber(ARGV[i * 2 - 1])
    local capacity = tonumber(ARGV[i * 2])
    local balance = tokens[i]
    if wait == 0 then balance = balance - 1 end
    redis.call('HSET', key, 'tokens', balance, 'at', now)
    redis.call('EXPIRE', key, math.min(60, math.max(1, math.ceil(2 * capacity / rate))))
end
return wait
