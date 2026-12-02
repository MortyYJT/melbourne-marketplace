local current = tonumber(redis.call('HGET', KEYS[1], 'version') or '0')
if tonumber(ARGV[1]) > current then
    redis.call('HSET', KEYS[1], 'version', ARGV[1], 'token', ARGV[2])
    redis.call('HDEL', KEYS[1], 'payload', 'expiresAt')
    redis.call('PEXPIRE', KEYS[1], 60000)
end
return 1
