-- One hash keeps the payload, high-water mark and rebuild owner together across eviction.
local key = KEYS[1]
local operation, version, owner = ARGV[1], ARGV[2], ARGV[3]
local floor = redis.call('HGET', key, 'version')
local function newer(a, b)
    if #a ~= #b then return #a > #b end
    return a > b
end

-- Version zero is reserved for a probe that has no known listing revision.
if floor and floor ~= '0' and (not string.match(floor, '^[1-9]%d*$') or newer(floor, '9223372036854775807')) then
    return 'UNAVAILABLE'
end
if not floor and redis.call('EXISTS', key) == 1 then return 'UNAVAILABLE' end

if operation == 'invalidate' then
    if floor and not newer(version, floor) then return 'UNCHANGED' end
    redis.call('HSET', key, 'version', version)
    redis.call('HDEL', key, 'payload', 'owner')
    redis.call('PEXPIRE', key, 60000)
    return 'ADVANCED'
end

if operation == 'release' or operation == 'fill' then
    if not floor or redis.call('HGET', key, 'owner') ~= owner then return 'LOST' end
    local lease = redis.call('HPTTL', key, 'FIELDS', 1, 'owner')[1]
    if lease <= 0 or lease > 2000 or newer(floor, version) then return 'LOST' end
    redis.call('HDEL', key, 'owner')
    if operation == 'release' then return 'RELEASED' end
    redis.call('HSET', key, 'version', version, 'payload', ARGV[4])
    redis.call('HPEXPIRE', key, ARGV[5], 'FIELDS', 1, 'payload')
    redis.call('PEXPIRE', key, 60000)
    return 'STORED'
end

if floor and newer(floor, version) then return 'STALE' end
if operation == 'begin' then
    if redis.call('HEXISTS', key, 'owner') == 1 then return 'BUSY' end
    redis.call('HSET', key, 'owner', owner, 'version', floor or '0')
    redis.call('HPEXPIRE', key, 2000, 'FIELDS', 1, 'owner')
    redis.call('PEXPIRE', key, 60000)
end

-- On begin the second read is inside the ownership boundary. The caller checks the exact envelope.
if floor == version then
    local ttl = redis.call('HPTTL', key, 'FIELDS', 1, 'payload')[1]
    local limit = version == '0' and 500 or 6000
    if ttl > 0 and ttl <= limit then return 'value:' .. redis.call('HGET', key, 'payload') end
end
return 'MISS'
