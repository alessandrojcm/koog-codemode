#!lua
-- RedisJournalStore.delete: remove a run's journal if the run has finished.
--
-- KEYS[1]  the run's hash
-- KEYS[2]  the run's records
-- KEYS[3]  the run's index
--
-- Returns {'ok'}, {'missing'} or {'running'}. Only {'ok'} deleted anything.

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

redis.call('DEL', run, records, index)
return {'ok'}
