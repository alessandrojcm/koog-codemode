#!lua
-- RedisSnapshotStore.put: keep a snapshot unless the run already has one for its build with as many delivered results.
--
-- KEYS[1]  the run's snapshots hash: field 'delivered:<build>' and field 'bytes:<build>' per build
-- ARGV[1]  the build
-- ARGV[2]  delivered, a canonical non-negative decimal integer
-- ARGV[3]  the snapshot's bytes
--
-- Returns 1 if it stored the snapshot, 0 if it kept the stored one.

local snapshots, build, delivered = KEYS[1], ARGV[1], ARGV[2]

local actual = redis.call('TYPE', snapshots)['ok']
if actual ~= 'hash' and actual ~= 'none' then
  return redis.error_reply('CODEMODE_CORRUPT ' .. snapshots .. ' holds a value of an unexpected type')
end

-- a > b, for canonical non-negative decimal integers. Lua numbers are doubles, so they are compared as text.
local function greater(a, b)
  if #a ~= #b then
    return #a > #b
  end
  return a > b
end

local stored = redis.call('HGET', snapshots, 'delivered:' .. build)
if stored and not greater(delivered, stored) then
  return 0
end
redis.call('HSET', snapshots, 'delivered:' .. build, delivered, 'bytes:' .. build, ARGV[3])
return 1
