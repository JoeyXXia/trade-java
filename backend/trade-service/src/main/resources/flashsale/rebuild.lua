-- Same-slot control + NEW epoch ledger. One INSTALL dispatch per durable SQL plan.
-- Retrying after an unknown dispatch uses CHECK, never INSTALL.
-- ARGV: op, previousEpoch, newEpoch, total, starts, ends, reconciledRemaining.
local op, previous, epoch = ARGV[1], ARGV[2], ARGV[3]
local total, remaining = tonumber(ARGV[4]), tonumber(ARGV[7])
if not total or not remaining or remaining < 0 or remaining > total then return {'UNAVAILABLE','-1'} end
local ct, st=redis.call('TYPE',KEYS[1]).ok,redis.call('TYPE',KEYS[2]).ok
if op=='INSTALL' and st=='none' then
    if ct~='none' and (ct~='hash' or redis.call('TTL',KEYS[1])~=-1 or redis.call('HGET',KEYS[1],'epoch')~=previous) then
        return {'EPOCH_CHANGED','-1'}
    end
    -- Partial failure leaves a missing/mismatching ledger or a PAUSED control, never full admission.
    redis.call('HSET',KEYS[1],'epoch',epoch,'total',ARGV[4],'starts',ARGV[5],'ends',ARGV[6],'gate','PAUSED')
    redis.call('HSET',KEYS[2],'epoch',epoch,'remaining',ARGV[7],'rebuild',epoch,'initial',ARGV[7])
    return {'READY',ARGV[7]}
end
if ct~='hash' or st~='hash' or redis.call('TTL',KEYS[1])~=-1 or redis.call('TTL',KEYS[2])~=-1 then
    return {'UNAVAILABLE','-1'}
end
if redis.call('HGET',KEYS[1],'epoch')~=epoch or redis.call('HGET',KEYS[2],'epoch')~=epoch then
    return {'EPOCH_CHANGED','-1'}
end
if redis.call('HGET',KEYS[1],'total')~=ARGV[4] or redis.call('HGET',KEYS[1],'starts')~=ARGV[5]
    or redis.call('HGET',KEYS[1],'ends')~=ARGV[6] or redis.call('HGET',KEYS[2],'rebuild')~=epoch
    or redis.call('HGET',KEYS[2],'initial')~=ARGV[7] then return {'UNAVAILABLE','-1'} end
local left=tonumber(redis.call('HGET',KEYS[2],'remaining'))
if not left or left<0 or left>remaining or left~=math.floor(left) then return {'UNAVAILABLE','-1'} end
local gate=redis.call('HGET',KEYS[1],'gate')
if gate~='OPEN' and gate~='PAUSED' then return {'UNAVAILABLE','-1'} end
if op=='OPEN' then redis.call('HSET',KEYS[1],'gate','OPEN') end
return {'READY',tostring(left)}
