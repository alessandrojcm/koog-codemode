#!lua
-- RedisJournalStore.complete: record a run's program result if the epoch is current and the run has not finished.
--
-- KEYS[1]  the run's hash
-- ARGV[1]  the writer's epoch
-- ARGV[2]  the output
--
-- Returns {'ok'}, {'missing'}, {'finished'} or {'fenced', currentEpoch}. Only {'ok'} wrote anything.

local run = KEYS[1]

local actual = redis.call('TYPE', run)['ok']
if actual ~= 'hash' and actual ~= 'none' then
  return redis.error_reply('CODEMODE_CORRUPT ' .. run .. ' holds a value of an unexpected type')
end

local current = redis.call('HGET', run, 'epoch')
if not current then
  return {'missing'}
end
if current ~= ARGV[1] then
  return {'fenced', current}
end
if redis.call('HEXISTS', run, 'output') == 1 then
  return {'finished'}
end

redis.call('HSET', run, 'output', ARGV[2])
return {'ok'}
