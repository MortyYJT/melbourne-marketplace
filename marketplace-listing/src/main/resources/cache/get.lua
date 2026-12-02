local value = redis.call('HGET', KEYS[1], 'payload')
if not value then return {} end
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local remaining = tonumber(redis.call('HGET', KEYS[1], 'expiresAt')) - now
if remaining <= 0 then return {} end
return {value, tostring(remaining)}
