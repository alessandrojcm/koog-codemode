/*
Journal and snapshot stores in Redis: an example of keeping durable runs in a storage of your own. They are written
against `codemode`'s public API only, and pass its contracts against a real Redis.

The keys and the Lua scripts are those of the Kotlin example (`kotlin/examples/journal-redis`), whose README describes
them. Redis runs a script atomically, so the check of a run's epoch and the write it guards can't be separated.
*/
package redis

import "core:crypto/hash"
import "core:encoding/hex"
import "core:fmt"
import "core:mem"
import "core:net"
import "core:strconv"
import "core:strings"
import "core:sync"
import "core:time"

import "../../../codemode"

// One connection to a standalone Redis, 7.2 or later, or to a primary. Any thread may use it; commands take turns. Set
// the first fields; it must not be moved once in use. Free it with `close`.
//
// Run Redis with `maxmemory-policy noeviction`: an evicted run would lose its records and reset its epoch.
Connection :: struct {
	// `host:port`.
	address:    string,
	// What every key starts with, without braces; empty is `codemode:`.
	prefix:     string,
	durability: Durability,
	// How long to wait for a reply; 0 is 10 seconds.
	timeout:    time.Duration,

	mutex:      sync.Mutex,
	socket:     Maybe(net.TCP_Socket),
	received:   [4096]byte,
	unread:     []byte,
}

// When a write to a journal returns, on top of what Redis's configuration makes durable. By default Redis replies once
// the primary has the write in memory; with `appendonly yes` and `appendfsync always` it is on disk by then. Otherwise
// wait here: for the primary's disk (`WAITAOF`), or for replicas to have received it (`WAIT`). A wait that falls short
// is an error, though the write stands and may survive.
Durability :: struct {
	fsynced:  bool,
	replicas: int,
	// 0 is 5 seconds.
	timeout:  time.Duration,
}

Reply :: union {
	string,
	i64,
	[]Reply,
}

close :: proc(c: ^Connection) {
	sync.mutex_guard(&c.mutex)
	disconnect(c)
}

@(private)
disconnect :: proc(c: ^Connection) {
	if socket, connected := c.socket.?; connected {
		net.close(socket)
	}
	c.socket = nil
	c.unread = nil
}

// Runs a command. The reply is in the temporary allocator.
command :: proc(c: ^Connection, args: ..string) -> (reply: Reply, err: codemode.Error) {
	sync.mutex_guard(&c.mutex)
	return exchange(c, args)
}

@(private)
exchange :: proc(c: ^Connection, args: []string) -> (reply: Reply, err: codemode.Error) {
	if c.socket == nil {
		socket, dialed := net.dial_tcp(c.address)
		if dialed != nil {
			return nil, codemode.failure(.Store, "Redis at %s can't be reached: %v", c.address, dialed)
		}
		_ = net.set_option(socket, .Receive_Timeout, c.timeout if c.timeout > 0 else 10 * time.Second)
		c.socket = socket
	}
	b := strings.builder_make(context.temp_allocator)
	fmt.sbprintf(&b, "*%d\r\n", len(args))
	for arg in args {
		fmt.sbprintf(&b, "$%d\r\n", len(arg))
		strings.write_string(&b, arg)
		strings.write_string(&b, "\r\n")
	}
	refused: string
	ok := false
	if _, sent := net.send_tcp(c.socket.?, b.buf[:]); sent == nil {
		reply, refused, ok = read_reply(c)
	}
	if !ok {
		// The command may have run: a write is reported as failed though it happened. The run then stops, and its recovery
		// finds what the journal has. It isn't sent again, which would fail as a repeated index.
		disconnect(c)
		return nil, codemode.failure(.Store, "the connection to Redis at %s was lost", c.address)
	}
	if refused != "" {
		return nil, codemode.failure(.Store, "Redis: %s", refused)
	}
	return reply, nil
}

@(private)
read_reply :: proc(c: ^Connection) -> (reply: Reply, refused: string, ok: bool) {
	line := read_line(c) or_return
	if line == "" {
		return
	}
	rest := line[1:]
	switch line[0] {
	case '+':
		return rest, "", true
	case '-':
		return nil, rest, true
	case ':':
		return strconv.parse_i64(rest, 10) or_return, "", true
	case '$':
		length := strconv.parse_int(rest, 10) or_return
		if length < 0 {
			return nil, "", true
		}
		data := make([]byte, length + 2, context.temp_allocator)
		for &b in data {
			b = read_byte(c) or_return
		}
		return string(data[:length]), "", true
	case '*':
		length := strconv.parse_int(rest, 10) or_return
		if length < 0 {
			return nil, "", true
		}
		items := make([]Reply, length, context.temp_allocator)
		for &item in items {
			item, refused = read_reply(c) or_return
			if refused != "" {
				return nil, refused, true
			}
		}
		return items, "", true
	}
	return
}

@(private)
read_line :: proc(c: ^Connection) -> (line: string, ok: bool) {
	b := strings.builder_make(context.temp_allocator)
	for {
		char := read_byte(c) or_return
		if char == '\n' {
			return strings.trim_suffix(strings.to_string(b), "\r"), true
		}
		strings.write_byte(&b, char)
	}
}

@(private)
read_byte :: proc(c: ^Connection) -> (b: byte, ok: bool) {
	if len(c.unread) == 0 {
		n, err := net.recv_tcp(c.socket.?, c.received[:])
		if err != nil || n == 0 {
			return 0, false
		}
		c.unread = c.received[:n]
	}
	b = c.unread[0]
	c.unread = c.unread[1:]
	return b, true
}

// ---------- Scripts ----------

@(private)
Script :: enum {
	Claim,
	Read,
	Record_Call,
	Complete,
	Delete,
	Snapshot_Put,
}

@(private)
SOURCES :: "../../../../kotlin/examples/journal-redis/src/main/resources/dev/alessandrojcm/codemode/redis/"

@(private, rodata)
scripts := [Script]string {
	.Claim        = #load(SOURCES + "claim.lua", string),
	.Read         = #load(SOURCES + "read.lua", string),
	.Record_Call  = #load(SOURCES + "record-call.lua", string),
	.Complete     = #load(SOURCES + "complete.lua", string),
	.Delete       = #load(SOURCES + "delete.lua", string),
	.Snapshot_Put = #load(SOURCES + "snapshot-put.lua", string),
}

// Runs a script by its digest, or in full if the server doesn't have it: after a restart, say. `EVALSHA` fails before it
// runs anything, so a script never runs twice. If `durable`, waits as `c.durability` asks when the script says `ok`.
@(private)
run :: proc(
	c: ^Connection,
	script: Script,
	keys: []string,
	args: []string,
	durable := false,
) -> (
	reply: Reply,
	err: codemode.Error,
) {
	source := scripts[script]
	sha, _ := hex.encode(hash.hash(.Insecure_SHA1, source, context.temp_allocator), context.temp_allocator)
	words := make([dynamic]string, context.temp_allocator)
	append(&words, "EVALSHA", string(sha), fmt.tprint(len(keys)))
	append(&words, ..keys)
	append(&words, ..args)

	// Held until the wait is over: `WAIT` and `WAITAOF` are for the writes of their own connection.
	sync.mutex_guard(&c.mutex)
	reply, err = exchange(c, words[:])
	if f, failed := err.(codemode.Failure); failed && strings.contains(codemode.failure_message(&f), "NOSCRIPT") {
		words[0], words[1] = "EVAL", source
		reply, err = exchange(c, words[:])
	}
	if err != nil {
		return nil, err
	}
	if durable && item(reply, 0) == "ok" {
		wait_until_durable(c) or_return
	}
	return reply, nil
}

@(private)
wait_until_durable :: proc(c: ^Connection) -> codemode.Error {
	d := c.durability
	timeout := fmt.tprint(i64((d.timeout if d.timeout > 0 else 5 * time.Second) / time.Millisecond))
	replicas := fmt.tprint(d.replicas)
	switch {
	case d.fsynced:
		reply := exchange(c, {"WAITAOF", "1", replicas, timeout}) or_return
		items, _ := reply.([]Reply)
		local, _ := items[0].(i64)
		remote, _ := items[1].(i64)
		if local < 1 || remote < i64(d.replicas) {
			return codemode.failure(.Store, "Redis wrote it, but it may not be on disk: %d primary, %d replicas", local, remote)
		}
	case d.replicas > 0:
		reply := exchange(c, {"WAIT", replicas, timeout}) or_return
		if reached, _ := reply.(i64); reached < i64(d.replicas) {
			return codemode.failure(.Store, "Redis wrote it, but only %d of %d replicas have it", reached, d.replicas)
		}
	}
	return nil
}

// The text at `index` of an array reply.
@(private)
item :: proc(reply: Reply, index: int) -> string {
	items, _ := reply.([]Reply)
	if index >= len(items) {
		return ""
	}
	value, _ := items[index].(string)
	return value
}

@(private)
number :: proc(text: string) -> i64 {
	value, _ := strconv.parse_i64(text, 10)
	return value
}

@(private)
clone :: proc(text: string, allocator: mem.Allocator) -> string {
	return strings.clone(text, allocator)
}
