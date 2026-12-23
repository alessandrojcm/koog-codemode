#!lua
-- RedisJournalStore.delete and deleteFinishedBefore: remove a run's journal if the run has finished, and, for
-- deleteFinishedBefore, started before a cutoff.
--
-- KEYS[1]  the run's hash
-- KEYS[2]  the run's records
-- KEYS[3]  the run's index
-- ARGV[1]  the cutoff, in milliseconds since the Unix epoch: delete only a run whose startEpochMs is less; '' for any
--
-- Returns {'ok'}, {'missing'}, {'running'} or {'kept'} (started at or after the cutoff). Only {'ok'} deleted anything.

local run, records, index = KEYS[1], KEYS[2], KEYS[3]

local actual = redis.call('TYPE', run)['ok']
if actual ~= 'hash' and actual ~= 'none' then
  return redis.error_reply('CODEMODE_CORRUPT ' .. run .. ' holds a value of an unexpected type')
end

if redis.call('EXISTS', run) == 0 then
  return {'missing'}
end
if redis.call('HEXISTS', run, 'output') == 0 then
  return {'running'}
end
-- Start times are milliseconds since 1970, far below 2^53, so Lua's doubles compare them exactly.
local cutoff = ARGV[1]
if cutoff ~= nil and cutoff ~= '' and tonumber(redis.call('HGET', run, 'startEpochMs')) >= tonumber(cutoff) then
  return {'kept'}
end

redis.call('DEL', run, records, index)
return {'ok'}
