#!lua
-- RedisJournalStore.recordCall: append a recorded call if the epoch is current and the run has not finished.
--
-- KEYS[1]  the run's hash
-- KEYS[2]  the run's records, a list in append order
-- KEYS[3]  the run's index: field 'seq:<seq>' holds the record's call id, field 'call:<callId>' its seq
-- ARGV[1]  the writer's epoch
-- ARGV[2]  the record's seq
-- ARGV[3]  the record's call id
-- ARGV[4]  the encoded record
--
-- Returns {'ok'}, {'missing'}, {'finished'}, {'fenced', currentEpoch}, {'duplicate-seq'} or {'duplicate-call'}.
-- Only {'ok'} wrote anything. Every check comes before the first write, because Redis does not roll a script back
-- when it fails half-way.

local run, records, index = KEYS[1], KEYS[2], KEYS[3]
local epoch, seq, callId = ARGV[1], ARGV[2], ARGV[3]

local function wrongType(key, expected)
  local actual = redis.call('TYPE', key)['ok']
  return actual ~= expected and actual ~= 'none'
end

if wrongType(run, 'hash') or wrongType(records, 'list') or wrongType(index, 'hash') then
  return redis.error_reply('CODEMODE_CORRUPT the keys of ' .. run .. ' hold values of unexpected types')
end

local current = redis.call('HGET', run, 'epoch')
if not current then
  return {'missing'}
end
if current ~= epoch then
  return {'fenced', current}
end
if redis.call('HEXISTS', run, 'output') == 1 then
  return {'finished'}
end
if redis.call('HEXISTS', index, 'seq:' .. seq) == 1 then
  return {'duplicate-seq'}
end
if redis.call('HEXISTS', index, 'call:' .. callId) == 1 then
  return {'duplicate-call'}
end

redis.call('HSET', index, 'seq:' .. seq, callId, 'call:' .. callId, seq)
redis.call('RPUSH', records, ARGV[4])
return {'ok'}
