/*
OpenTelemetry spans for code mode, sent to a collector as OTLP/JSON over HTTP.

	tracer := opentelemetry.Tracer{service = "billing"}
	defer opentelemetry.destroy(&tracer)
	mode.observer = opentelemetry.observer(&tracer)
	...
	opentelemetry.flush(&tracer)

Each `codemode.run` is an `execute_tool <code-mode tool>` span, and each tool call its program makes an
`execute_tool <tool>` child of that. A durable run's span says what was replayed, since replayed calls have no spans:
`codemode.run.id`, `codemode.run.epoch`, `codemode.run.resumed_from_snapshot`, `codemode.run.replayed_calls`,
`codemode.run.live_calls` and `codemode.run.recorded_result`.

There is no OpenTelemetry SDK for Odin, so this is as much of one as those spans need. To make them children of a span of
yours, start it with `start_span` and give it to `observer`; for a tool's own spans, `call_span` is their parent.
*/
package opentelemetry

import "core:crypto"
import "core:encoding/hex"
import "core:fmt"
import "core:mem"
import "core:net"
import "core:strings"
import "core:sync"
import "core:time"

import "../codemode"

// Makes spans, from any thread, and keeps those that ended until `flush`. Set the first fields; it must not be moved
// once in use. Free it with `destroy`.
Tracer :: struct {
	service:   string,
	// The collector's OTLP/HTTP address; empty is `127.0.0.1:4318`. There is no TLS: a collector next to the process
	// forwards what has to leave the machine.
	endpoint:  string,

	mutex:     sync.Mutex,
	allocator: mem.Allocator,
	// By `Program.id`, and by call key.
	programs:  map[u64]^Span,
	calls:     map[string]^Span,
	// As OTLP's JSON.
	ended:     [dynamic]string,
}

// The spans kept while the collector can't be reached. Further ones are dropped.
MAX_SPANS :: 10_000

Span :: struct {
	trace_id:   [16]byte,
	id:         [8]byte,
	// Zero is none.
	parent_id:  [8]byte,
	name:       string,
	started:    time.Time,
	attributes: strings.Builder,
}

@(private)
Attribute :: union {
	string,
	i64,
	bool,
}

destroy :: proc(t: ^Tracer) {
	for _, span in t.programs {
		free_span(t, span)
	}
	delete(t.programs)
	for key, span in t.calls {
		delete(key, t.allocator)
		free_span(t, span)
	}
	delete(t.calls)
	for json in t.ended {
		delete(json, t.allocator)
	}
	delete(t.ended)
	t^ = {
		service  = t.service,
		endpoint = t.endpoint,
	}
}

// Traces the programs of the `Code_Mode` it is given to, as children of `parent` if there is one.
observer :: proc(t: ^Tracer, parent: ^Span = nil) -> codemode.Observer {
	return {data = t, scope = parent, on_event = on_event}
}

// Starts a span, which `end_span` ends and frees. `trace_parent` is a W3C `traceparent` header to continue, if `parent`
// is nil.
start_span :: proc(t: ^Tracer, name: string, parent: ^Span = nil, trace_parent := "") -> ^Span {
	sync.mutex_guard(&t.mutex)
	span := new_span(t, name, parent)
	if parent == nil && len(trace_parent) >= 55 {
		trace_id, trace_err := hex.decode(transmute([]byte)trace_parent[3:35], context.temp_allocator)
		parent_id, parent_err := hex.decode(transmute([]byte)trace_parent[36:52], context.temp_allocator)
		if trace_err == nil && parent_err == nil {
			copy(span.trace_id[:], trace_id)
			copy(span.parent_id[:], parent_id)
		}
	}
	return span
}

// Ends a span that `start_span` started, as failed if `error` is given.
end_span :: proc(t: ^Tracer, span: ^Span, error := "") {
	sync.mutex_guard(&t.mutex)
	finish(t, span, error)
}

// The W3C `traceparent` header that makes another service's spans children of `span`. In the temporary allocator.
trace_parent :: proc(span: ^Span) -> string {
	return fmt.tprintf("00-%s-%s-01", hex_of(span.trace_id[:]), hex_of(span.id[:]))
}

// The span of the tool call that `call` is, for as long as the tool runs, or nil if it isn't traced.
call_span :: proc(t: ^Tracer, call: codemode.Program_Call) -> ^Span {
	sync.mutex_guard(&t.mutex)
	return t.calls[call.key]
}

// `t.mutex` is held in what follows.

@(private)
new_span :: proc(t: ^Tracer, name: string, parent: ^Span) -> ^Span {
	if t.allocator.procedure == nil {
		t.allocator = context.allocator
		t.programs.allocator = t.allocator
		t.calls.allocator = t.allocator
		t.ended.allocator = t.allocator
	}
	span := new(Span, t.allocator)
	span.name = strings.clone(name, t.allocator)
	span.started = time.now()
	span.attributes = strings.builder_make(t.allocator)
	crypto.rand_bytes(span.id[:])
	if parent != nil {
		span.trace_id = parent.trace_id
		span.parent_id = parent.id
	} else {
		crypto.rand_bytes(span.trace_id[:])
	}
	return span
}

@(private)
free_span :: proc(t: ^Tracer, span: ^Span) {
	delete(span.name, t.allocator)
	strings.builder_destroy(&span.attributes)
	free(span, t.allocator)
}

@(private)
set :: proc(span: ^Span, key: string, value: Attribute) {
	b := &span.attributes
	fmt.sbprintf(b, `%s{{"key":%s,"value":`, "," if strings.builder_len(b^) > 0 else "", codemode.quote(key))
	switch v in value {
	case string:
		fmt.sbprintf(b, `{{"stringValue":%s}}}}`, codemode.quote(v))
	case i64:
		// OTLP's JSON has 64-bit integers as strings.
		fmt.sbprintf(b, `{{"intValue":"%d"}}}}`, v)
	case bool:
		fmt.sbprintf(b, `{{"boolValue":%v}}}}`, v)
	}
}

@(private)
hex_of :: proc(bytes: []byte) -> string {
	text, _ := hex.encode(bytes, context.temp_allocator)
	return string(text)
}

@(private)
finish :: proc(t: ^Tracer, span: ^Span, error: string) {
	if len(t.ended) < MAX_SPANS {
		b := strings.builder_make(t.allocator)
		fmt.sbprintf(&b, `{{"traceId":"%s","spanId":"%s",`, hex_of(span.trace_id[:]), hex_of(span.id[:]))
		if span.parent_id != {} {
			fmt.sbprintf(&b, `"parentSpanId":"%s",`, hex_of(span.parent_id[:]))
		}
		fmt.sbprintf(
			&b,
			`"name":%s,"kind":1,"startTimeUnixNano":"%d","endTimeUnixNano":"%d","attributes":[%s],"status":`,
			codemode.quote(span.name),
			time.time_to_unix_nano(span.started),
			time.time_to_unix_nano(time.now()),
			strings.to_string(span.attributes),
		)
		if error != "" {
			fmt.sbprintf(&b, `{{"code":2,"message":%s}}}}`, codemode.quote(error))
		} else {
			strings.write_string(&b, "{}}")
		}
		append(&t.ended, strings.to_string(b))
	}
	free_span(t, span)
}

// ---------- Events ----------

@(private)
start_tool_span :: proc(t: ^Tracer, tool, call_id: string, parent: ^Span) -> ^Span {
	span := new_span(t, fmt.tprintf("execute_tool %s", tool), parent)
	set(span, "gen_ai.operation.name", "execute_tool")
	set(span, "gen_ai.tool.name", tool)
	if call_id != "" {
		set(span, "gen_ai.tool.call.id", call_id)
	}
	return span
}

@(private)
on_event :: proc(observer: codemode.Observer, event: codemode.Event) {
	t := (^Tracer)(observer.data)
	scope := (^Span)(observer.scope)
	sync.mutex_guard(&t.mutex)
	switch e in event {
	case codemode.Program_Started:
		t.programs[e.id] = start_tool_span(t, e.tool, e.call_id, scope)
	case codemode.Program_Ended:
		error := ""
		if f, stopped := e.err.(codemode.Failure); stopped {
			error = strings.clone(codemode.failure_message(&f), context.temp_allocator)
		} else if f, failed := e.result.(codemode.Program_Failure); failed {
			error = fmt.tprintf("%s: %s", f.kind, f.message)
		}
		_, span := delete_key(&t.programs, e.id)
		finish(t, span, error)
	case codemode.Tool_Started:
		parent := t.programs[e.call.program_id] if e.call.program_id != 0 else scope
		span := start_tool_span(t, e.tool, e.call.key, parent)
		t.calls[strings.clone(e.call.key, t.allocator)] = span
	case codemode.Tool_Ended:
		error := ""
		switch f in e.err {
		case string:
			error = f if f != "" else "failed"
		case codemode.Failure:
			stopped := f
			error = strings.clone(codemode.failure_message(&stopped), context.temp_allocator)
		}
		key, span := delete_key(&t.calls, e.call.key)
		delete(key, t.allocator)
		finish(t, span, error)
	case codemode.Run_Report:
		span := t.programs[e.program_id]
		set(span, "codemode.run.id", e.run_id)
		if e.epoch > 0 {
			set(span, "codemode.run.epoch", e.epoch)
		}
		if e.resumed_from_snapshot > 0 {
			set(span, "codemode.run.resumed_from_snapshot", i64(e.resumed_from_snapshot))
		}
		set(span, "codemode.run.replayed_calls", i64(e.replayed))
		set(span, "codemode.run.live_calls", i64(e.live))
		set(span, "codemode.run.recorded_result", e.returned_recorded_result)
	}
}

// ---------- Export ----------

// Why spans weren't sent. They are kept for the next `flush`.
Export_Error :: union #shared_nil {
	net.Network_Error,
	net.TCP_Send_Error,
	net.TCP_Recv_Error,
	Refused,
}

// The collector's answer was not a 2xx.
Refused :: enum {
	None,
	Refused,
}

@(private)
TIMEOUT :: 5 * time.Second

// Sends the spans that have ended to the collector.
flush :: proc(t: ^Tracer) -> Export_Error {
	sync.mutex_lock(&t.mutex)
	spans := t.ended
	t.ended = make([dynamic]string, t.allocator if t.allocator.procedure != nil else context.allocator)
	sync.mutex_unlock(&t.mutex)

	err := send(t, spans[:]) if len(spans) > 0 else nil
	sync.mutex_guard(&t.mutex)
	for json in spans {
		if err != nil && len(t.ended) < MAX_SPANS {
			append(&t.ended, json)
		} else {
			delete(json, t.allocator)
		}
	}
	delete(spans)
	return err
}

@(private)
send :: proc(t: ^Tracer, spans: []string) -> Export_Error {
	endpoint := t.endpoint if t.endpoint != "" else "127.0.0.1:4318"
	service := codemode.quote(t.service if t.service != "" else "unknown_service")
	body := fmt.tprintf(
		`{{"resourceSpans":[{{"resource":{{"attributes":[{{"key":"service.name","value":{{"stringValue":%s}}}}]}},` +
		`"scopeSpans":[{{"scope":{{"name":"codemode"}},"spans":[%s]}}]}}]}}`,
		service,
		strings.join(spans, ",", context.temp_allocator),
	)
	request := fmt.tprintf(
		"POST /v1/traces HTTP/1.1\r\nHost: %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\n" +
		"Connection: close\r\n\r\n%s",
		endpoint,
		len(body),
		body,
	)
	socket := net.dial_tcp(endpoint) or_return
	defer net.close(socket)
	_ = net.set_option(socket, .Receive_Timeout, TIMEOUT)
	_ = net.set_option(socket, .Send_Timeout, TIMEOUT)
	_, sent := net.send_tcp(socket, transmute([]byte)request)
	if sent != nil {
		return sent
	}
	// `HTTP/1.1 200`
	status: [12]byte
	read := 0
	for read < len(status) {
		n, received := net.recv_tcp(socket, status[read:])
		if received != nil {
			return received
		}
		if n == 0 {
			break
		}
		read += n
	}
	return nil if read == len(status) && status[9] == '2' else Refused.Refused
}
