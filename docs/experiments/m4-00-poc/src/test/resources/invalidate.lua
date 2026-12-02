local current = tonumber(redis.call('HGET', KEYS[1], 'version') or '0')
local incoming = tonumber(ARGV[1])
if incoming > current then
    redis.call('HSET', KEYS[1], 'version', ARGV[1], 'token', ARGV[2])
    redis.call('HDEL', KEYS[1], 'payload', 'expiresAt', 'begunAt')
    redis.call('PEXPIRE', KEYS[1], 60000)
end
-- A reader may already have filled this revision before the writer's afterCommit.
if incoming >= current then
    redis.call('PUBLISH', 'listing-detail-invalidated-v1',
        cjson.encode({listingId = ARGV[3], readVersion = incoming}))
end
return 1
