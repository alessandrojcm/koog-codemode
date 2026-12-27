package redis_tests

import "core:fmt"
import "core:strings"
import "core:sync"
import "core:testing"
import "core:time"

import "../../codemode"
import "../../contract"
import "../../examples/journal_redis/redis"

ADDRESS :: "127.0.0.1:16380"

// Keys of the test's own on docker-compose.yml's Redis.
open :: proc(c: ^redis.Connection) {
	@(static) last: int
	c.address = ADDRESS
	c.prefix = fmt.aprintf("t%d-%d:", time.time_to_unix_nano(time.now()), sync.atomic_add(&last, 1))
}

close :: proc(t: ^testing.T, c: ^redis.Connection) {
	script :: "for _, k in ipairs(redis.call('KEYS', ARGV[1])) do redis.call('DEL', k) end"
	_, err := redis.command(c, "EVAL", script, "0", fmt.tprintf("%s*", c.prefix))
	testing.expect_value(t, err, nil)
	redis.close(c)
	delete(c.prefix)
}

@(test)
the_stores_keep_their_contracts :: proc(t: ^testing.T) {
	c: redis.Connection
	open(&c)
	defer close(t, &c)
	other := redis.Connection {
		address    = c.address,
		prefix     = c.prefix,
		durability = {fsynced = true},
	}
	defer redis.close(&other)
	contract.journal_store_contract(t, redis.journal_store(&c), redis.journal_store(&other))
	contract.snapshot_store_contract(t, redis.snapshot_store(&c))
}

@(test)
a_write_that_too_few_replicas_have_is_an_error :: proc(t: ^testing.T) {
	c: redis.Connection
	open(&c)
	defer close(t, &c)
	c.durability = {
		replicas = 1,
		timeout  = 50 * time.Millisecond,
	}
	store := redis.journal_store(&c)
	_, err := store.claim(store.data, {run_id = "run-1"}, nil, context.temp_allocator)
	expect_store_failure(t, err, "only 0 of 1 replicas")
}

@(test)
a_redis_that_cannot_be_reached_is_an_error :: proc(t: ^testing.T) {
	c := redis.Connection {
		address = "127.0.0.1:1",
	}
	defer redis.close(&c)
	store := redis.journal_store(&c)
	_, err := store.read(store.data, "run-1", context.temp_allocator)
	expect_store_failure(t, err, "can't be reached")
}

// A connection the server closed is an error once, and then replaced.
@(test)
a_lost_connection_is_replaced :: proc(t: ^testing.T) {
	c, admin: redis.Connection
	open(&c)
	defer close(t, &c)
	admin.address = ADDRESS
	defer redis.close(&admin)
	id, err := redis.command(&c, "CLIENT", "ID")
	testing.expect_value(t, err, nil)
	_, err = redis.command(&admin, "CLIENT", "KILL", "ID", fmt.tprint(id))
	testing.expect_value(t, err, nil)
	_, err = redis.command(&c, "PING")
	expect_store_failure(t, err, "was lost")
	_, err = redis.command(&c, "PING")
	testing.expect_value(t, err, nil)
}

expect_store_failure :: proc(t: ^testing.T, err: codemode.Error, part: string, loc := #caller_location) {
	f, failed := err.(codemode.Failure)
	testing.expect(t, failed && f.kind == .Store, "should have failed as Store", loc = loc)
	message := codemode.failure_message(&f)
	testing.expectf(t, strings.contains(message, part), "%q should have %q", message, part, loc = loc)
}
