if redis.call('EXISTS', KEYS[1]) == 0 then
    redis.call('HSET', KEYS[1], 'token', ARGV[1], 'version', '0')
    redis.call('PEXPIRE', KEYS[1], 60000)
end
return redis.call('HGET', KEYS[1], 'token')
