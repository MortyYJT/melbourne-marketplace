-- Never recreate a missing fence: eviction/restart must make an old reader lose.
if redis.call('HGET', KEYS[1], 'token') ~= ARGV[1] then return 0 end
local floor = tonumber(redis.call('HGET', KEYS[1], 'version'))
if tonumber(ARGV[2]) < floor then return 0 end
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
if now >= tonumber(ARGV[3]) or now >= tonumber(ARGV[4]) then return 0 end
redis.call('HSET', KEYS[1], 'version', ARGV[2], 'expiresAt', ARGV[4], 'payload', ARGV[5])
redis.call('PEXPIRE', KEYS[1], 60000)
return 1
