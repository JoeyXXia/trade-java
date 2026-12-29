-- Both explicit keys share {activityId}. No TTL and no implicit initialization.
-- ARGV: operation, epoch, total, startsMicros, endsMicros, attemptId, buyerId.
local op, epoch, total = ARGV[1], ARGV[2], tonumber(ARGV[3])
local starts, ends = tonumber(ARGV[4]), tonumber(ARGV[5])
if not total or total < 1 or total ~= math.floor(total) or not starts or not ends or starts >= ends then
    return {'UNAVAILABLE', '-1'}
end
local ct, st = redis.call('TYPE', KEYS[1]).ok, redis.call('TYPE', KEYS[2]).ok
if op == 'INIT' and ct == 'none' and st == 'none' then
    -- Partial execution fails closed. The SQL claim forbids another INIT.
    redis.call('HSET', KEYS[1], 'epoch', epoch, 'total', ARGV[3], 'starts', ARGV[4], 'ends', ARGV[5])
    redis.call('HSET', KEYS[2], 'epoch', epoch, 'remaining', ARGV[3])
    return {'READY', ARGV[3]}
end
-- Fence the old epoch even when its old ledger was lost entirely.
if (op == 'ADMIT' or op == 'RELEASE' or op == 'LOOKUP')
    and ct == 'hash' and redis.call('HGET', KEYS[1], 'epoch') ~= epoch then return {'EPOCH_CHANGED', '-1'} end
if ct ~= 'hash' or st ~= 'hash' then return {'UNAVAILABLE', '-1'} end
if redis.call('HGET', KEYS[1], 'epoch') ~= epoch or redis.call('HGET', KEYS[2], 'epoch') ~= epoch then
    return {'EPOCH_CHANGED', '-1'}
end
if redis.call('HGET', KEYS[1], 'total') ~= ARGV[3]
    or redis.call('HGET', KEYS[1], 'starts') ~= ARGV[4]
    or redis.call('HGET', KEYS[1], 'ends') ~= ARGV[5]
    or redis.call('TTL', KEYS[1]) ~= -1 or redis.call('TTL', KEYS[2]) ~= -1 then
    return {'UNAVAILABLE', '-1'}
end
local remaining = tonumber(redis.call('HGET', KEYS[2], 'remaining'))
if not remaining or remaining < 0 or remaining > total or remaining ~= math.floor(remaining) then
    return {'UNAVAILABLE', '-1'}
end
if op == 'INIT' or op == 'STATUS' then return {'READY', tostring(remaining)} end
if op ~= 'ADMIT' and op ~= 'LOOKUP' and op ~= 'RELEASE' then return {'UNAVAILABLE', '-1'} end
if op == 'ADMIT' and (redis.call('HGET',KEYS[1],'gate') or 'OPEN') ~= 'OPEN' then
    return {'UNAVAILABLE','-1'}
end
local attempt, buyer = ARGV[6], ARGV[7]
if not attempt or not buyer then return {'UNAVAILABLE', '-1'} end
local field = 'attempt:' .. attempt
local previous = redis.call('HGET', KEYS[2], field)
if previous then
    local owner, decision, left = string.match(previous, '^(%d+)|([A-Z_]+)|(%d+)$')
    if owner ~= buyer then return {'IDENTITY_CONFLICT', '-1'} end
    if (decision ~= 'ADMITTED' and decision ~= 'SOLD_OUT' and decision ~= 'ENDED' and decision ~= 'LIMIT')
        and decision ~= 'RETURNED' and decision ~= 'CANCELED' then return {'UNAVAILABLE', '-1'} end
    if not tonumber(left) or tonumber(left) > total then return {'UNAVAILABLE', '-1'} end
    if op == 'RELEASE' and decision == 'ADMITTED' then
        if redis.call('HGET', KEYS[2], 'buyer:' .. buyer) ~= attempt or remaining >= total then
            return {'UNAVAILABLE', '-1'}
        end
        remaining = remaining + 1
        -- Keep a terminal tombstone; one command updates result, balance and buyer binding.
        redis.call('HSET', KEYS[2], 'remaining', tostring(remaining), 'buyer:' .. buyer, '',
            field, buyer .. '|RETURNED|' .. tostring(remaining))
        return {'RETURNED', tostring(remaining)}
    end
    if op == 'RELEASE' and decision ~= 'RETURNED' and decision ~= 'CANCELED' then
        if redis.call('HGET', KEYS[2], 'buyer:' .. buyer) == attempt then return {'UNAVAILABLE', '-1'} end
        redis.call('HSET', KEYS[2], field, buyer .. '|CANCELED|' .. tostring(remaining))
        return {'CANCELED', tostring(remaining)}
    end
    return {decision, left}
end
if op == 'RELEASE' then
    if redis.call('HGET', KEYS[2], 'buyer:' .. buyer) == attempt then return {'UNAVAILABLE', '-1'} end
    redis.call('HSET', KEYS[2], field, buyer .. '|CANCELED|' .. tostring(remaining))
    return {'CANCELED', tostring(remaining)}
end
if op == 'LOOKUP' then return {'PENDING', '-1'} end
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000000 + tonumber(clock[2])
if now < starts then return {'NOT_STARTED', '-1'} end
local decision = 'ADMITTED'
if now >= ends then decision = 'ENDED'
elseif (redis.call('HGET', KEYS[2], 'buyer:' .. buyer) or '') ~= '' then decision = 'LIMIT'
elseif remaining == 0 then decision = 'SOLD_OUT' end
if decision == 'ADMITTED' then
    remaining = remaining - 1
    -- Debit, buyer binding and replay result are one Redis command.
    redis.call('HSET', KEYS[2], 'remaining', tostring(remaining), 'buyer:' .. buyer, attempt,
        field, buyer .. '|' .. decision .. '|' .. tostring(remaining))
else
    redis.call('HSET', KEYS[2], field, buyer .. '|' .. decision .. '|' .. tostring(remaining))
end
return {decision, tostring(remaining)}
