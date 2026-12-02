local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
if redis.call('EXISTS', KEYS[1]) == 0 then
    redis.call('HSET', KEYS[1], 'version', '0')
end
-- Each load gets a new token so another begin cannot renew an older load's budget.
redis.call('HSET', KEYS[1], 'token', ARGV[1], 'begunAt', now)
redis.call('PEXPIRE', KEYS[1], 60000)
return {ARGV[1], tostring(now)}
