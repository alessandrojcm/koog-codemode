#!lua flags=no-writes
-- RedisJournalStore.read: a program run's journal, as one consistent snapshot.
--
-- KEYS[1]  the run's hash
-- KEYS[2]  the run's records
--
-- Returns {'ok', programHash, seed, startEpochMs, epoch, finished ('1' or '0'), output, codeModeTool, record...}, or
-- {'missing'}.
-- A script runs atomically, so the header, epoch, output and records all come from the same moment.

local run, records = KEYS[1], KEYS[2]

if redis.call('EXISTS', run) == 0 then
  return {'missing'}
end

local fields = redis.call('HMGET', run, 'programHash', 'seed', 'startEpochMs', 'epoch', 'output', 'codeModeTool')
local reply = {'ok', fields[1], fields[2], fields[3], fields[4], fields[5] and '1' or '0', fields[5] or '', fields[6] or ''}
for _, record in ipairs(redis.call('LRANGE', records, 0, -1)) do
  reply[#reply + 1] = record
end
return reply
