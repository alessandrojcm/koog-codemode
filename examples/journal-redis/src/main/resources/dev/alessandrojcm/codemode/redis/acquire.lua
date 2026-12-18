#!lua
-- RedisJournalStore.acquire: create a program run at its first epoch, or raise its epoch, and return its journal.
--
-- KEYS[1]  the run's hash: programHash, seed, startEpochMs, codeModeTool, epoch, and output once finished
-- KEYS[2]  the run's records, a list in append order
-- ARGV[1..3]  the header for a new run: programHash, seed, startEpochMs
-- ARGV[4]  the explicit epoch, or '' for the current epoch plus 1
-- ARGV[5]  the header's code-mode tool for a new run, or '' for none
--
-- Returns {'ok', programHash, seed, startEpochMs, epoch, finished ('1' or '0'), output, codeModeTool, record...}, or
-- {'fenced', currentEpoch} when the explicit epoch is not greater than the current one.
--
-- Epochs stay decimal strings: Lua numbers are doubles, exact only up to 2^53, and an epoch is a 64-bit integer.
-- Every check comes before the first write, because Redis does not roll a script back when it fails half-way.

local run, records = KEYS[1], KEYS[2]

local function wrongType(key, expected)
  local actual = redis.call('TYPE', key)['ok']
  return actual ~= expected and actual ~= 'none'
end

if wrongType(run, 'hash') or wrongType(records, 'list') then
  return redis.error_reply('CODEMODE_CORRUPT the keys of ' .. run .. ' hold values of unexpected types')
end

-- a > b, for canonical decimal integers (no leading zeros, '-' for negatives) where b >= 0.
local function greater(a, b)
  if string.sub(a, 1, 1) == '-' then
    return false
  end
  if #a ~= #b then
    return #a > #b
  end
  return a > b
end

local exists = redis.call('EXISTS', run) == 1
local current = redis.call('HGET', run, 'epoch') or '0'
local explicit = ARGV[4]

if explicit ~= '' and not greater(explicit, current) then
  return {'fenced', current}
end

if not exists then
  redis.call('HSET', run, 'programHash', ARGV[1], 'seed', ARGV[2], 'startEpochMs', ARGV[3])
  if ARGV[5] ~= '' then
    redis.call('HSET', run, 'codeModeTool', ARGV[5])
  end
end
if explicit == '' then
  -- HINCRBY adds in exact 64-bit arithmetic; its reply would reach Lua as a double, so the result is read back below.
  redis.call('HINCRBY', run, 'epoch', 1)
else
  redis.call('HSET', run, 'epoch', explicit)
end

local fields = redis.call('HMGET', run, 'programHash', 'seed', 'startEpochMs', 'epoch', 'output', 'codeModeTool')
local reply = {'ok', fields[1], fields[2], fields[3], fields[4], fields[5] and '1' or '0', fields[5] or '', fields[6] or ''}
for _, record in ipairs(redis.call('LRANGE', records, 0, -1)) do
  reply[#reply + 1] = record
end
return reply
