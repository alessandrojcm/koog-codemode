package opentelemetry_tests

import "core:encoding/json"
import "core:fmt"
import "core:net"
import "core:strings"
import "core:testing"
import "core:thread"

import "../../codemode"
import "../../opentelemetry"
import "../../internal"

Nothing :: struct {}

// A collector that takes one request.
Collector :: struct {
	socket:  net.TCP_Socket,
	status:  string,
	request: strings.Builder,
	thread:  ^thread.Thread,
}

listen :: proc(t: ^testing.T, c: ^Collector, status := "200 OK") -> (endpoint: string) {
	err: net.Network_Error
	c.socket, err = net.listen_tcp({net.IP4_Loopback, 0})
	testing.expect_value(t, err, nil)
	c.status = status
	bound, _ := net.bound_endpoint(c.socket)
	c.thread = internal.start_thread(c, collect, context, context.allocator)
	return net.endpoint_to_string(bound, context.temp_allocator)
}

collect :: proc(c: ^Collector) {
	client, _, _ := net.accept_tcp(c.socket)
	defer net.close(client)
	buffer: [4096]byte
	for {
		n, _ := net.recv_tcp(client, buffer[:])
		strings.write_bytes(&c.request, buffer[:n])
		text := strings.to_string(c.request)
		body := strings.index(text, "\r\n\r\n")
		if n == 0 || (body >= 0 && strings.has_suffix(text, "}]}]}")) {
			break
		}
	}
	_, _ = net.send_tcp(client, transmute([]byte)fmt.tprintf("HTTP/1.1 %s\r\nContent-Length: 0\r\n\r\n", c.status))
}

received :: proc(c: ^Collector) -> string {
	thread.destroy(c.thread)
	net.close(c.socket)
	return strings.to_string(c.request)
}

Span :: struct {
	traceId, spanId, parentSpanId, name: string,
	attributes:                          []struct {
		key:   string,
		value: json.Value,
	},
	status:                              struct {
		code:    int,
		message: string,
	},
}

spans_of :: proc(t: ^testing.T, request: string) -> map[string]Span {
	testing.expect(t, strings.has_prefix(request, "POST /v1/traces HTTP/1.1\r\n"))
	body: struct {
		resourceSpans: []struct {
			scopeSpans: []struct {
				spans: []Span,
			},
		},
	}
	text := request[strings.index(request, "\r\n\r\n") + 4:]
	testing.expect_value(t, json.unmarshal_string(text, &body, allocator = context.temp_allocator), nil)
	spans := make(map[string]Span, context.temp_allocator)
	for span in body.resourceSpans[0].scopeSpans[0].spans {
		spans[span.name] = span
	}
	return spans
}

attribute :: proc(span: Span, key: string) -> string {
	for a in span.attributes {
		if a.key == key {
			for _, value in a.value.(json.Object) {
				return fmt.tprint(value)
			}
		}
	}
	return ""
}

@(test)
a_programs_calls_are_children_of_its_span_and_a_tools_own_spans_of_the_calls :: proc(t: ^testing.T) {
	collector: Collector
	defer strings.builder_destroy(&collector.request)
	tracer := opentelemetry.Tracer {
		service  = "test",
		endpoint = listen(t, &collector),
	}
	defer opentelemetry.destroy(&tracer)
	inner :: proc(tracer: ^opentelemetry.Tracer, _: Nothing, call: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		query := opentelemetry.start_span(tracer, "query", opentelemetry.call_span(tracer, call))
		opentelemetry.end_span(tracer, query)
		return 1, nil
	}
	fails :: proc(_: Nothing, _: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		return 0, "Division by zero"
	}
	REMOTE :: "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
	agent := opentelemetry.start_span(&tracer, "agent", trace_parent = REMOTE)
	testing.expect(t, strings.has_prefix(opentelemetry.trace_parent(agent), REMOTE[:36]))
	mode := codemode.Code_Mode {
		tools    = {codemode.tool("inner", "", &tracer, inner), codemode.tool("fails", "", fails)},
		observer = opentelemetry.observer(&tracer, agent),
	}
	code := "await tools.inner({}); await tools.fails({})"
	result, err := codemode.run(mode, code, {call_id = "c1"}, context.temp_allocator)
	testing.expect_value(t, err, nil)
	_, failed := result.(codemode.Program_Failure)
	testing.expect(t, failed)
	opentelemetry.end_span(&tracer, agent)
	testing.expect_value(t, opentelemetry.flush(&tracer), nil)

	spans := spans_of(t, received(&collector))
	testing.expect_value(t, len(spans), 5)
	pairs := [][2]string {
		{"query", "execute_tool inner"},
		{"execute_tool inner", "execute_tool run_code"},
		{"execute_tool fails", "execute_tool run_code"},
		{"execute_tool run_code", "agent"},
	}
	for pair in pairs {
		testing.expect_value(t, spans[pair[0]].parentSpanId, spans[pair[1]].spanId)
		testing.expect_value(t, spans[pair[0]].traceId, "0af7651916cd43dd8448eb211c80319c")
	}
	testing.expect_value(t, spans["agent"].parentSpanId, "b7ad6b7169203331")
	program := spans["execute_tool run_code"]
	testing.expect_value(t, attribute(program, "gen_ai.tool.call.id"), "c1")
	testing.expect_value(t, program.status.code, 2)
	testing.expect(t, strings.has_prefix(program.status.message, "ExecutionFailure: "))
	testing.expect_value(t, spans["execute_tool fails"].status.message, "Division by zero")
	testing.expect_value(t, spans["execute_tool inner"].status.code, 0)
}

@(test)
a_durable_runs_span_says_what_was_replayed :: proc(t: ^testing.T) {
	store: codemode.Memory_Store
	defer codemode.destroy_memory_store(&store)
	one :: proc(_: Nothing, _: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		return 1, nil
	}
	for recorded in ([]bool{false, true}) {
		collector: Collector
		defer strings.builder_destroy(&collector.request)
		tracer: opentelemetry.Tracer
		defer opentelemetry.destroy(&tracer)
		tracer.endpoint = listen(t, &collector)
		mode := codemode.Code_Mode {
			tools    = {codemode.tool("one", "", one)},
			observer = opentelemetry.observer(&tracer),
		}
		options := codemode.Run_Options {
			session_id = "s",
			call_id = "c",
			durable = codemode.Durable{journal = codemode.memory_journal_store(&store)},
		}
		_, err := codemode.run(mode, "return tools.one({})", options, context.temp_allocator)
		testing.expect_value(t, err, nil)
		testing.expect_value(t, opentelemetry.flush(&tracer), nil)
		span := spans_of(t, received(&collector))["execute_tool run_code"]
		testing.expect_value(t, attribute(span, "codemode.run.id"), "s:c")
		testing.expect_value(t, attribute(span, "codemode.run.recorded_result"), "true" if recorded else "false")
		testing.expect_value(t, attribute(span, "codemode.run.live_calls"), "0" if recorded else "1")
	}
}

@(test)
spans_are_kept_until_a_collector_takes_them :: proc(t: ^testing.T) {
	tracer := opentelemetry.Tracer {
		endpoint = "127.0.0.1:1",
	}
	defer opentelemetry.destroy(&tracer)
	opentelemetry.end_span(&tracer, opentelemetry.start_span(&tracer, "one"))
	testing.expect(t, opentelemetry.flush(&tracer) != nil, "nothing listens there")

	busy: Collector
	defer strings.builder_destroy(&busy.request)
	tracer.endpoint = listen(t, &busy, "503 Service Unavailable")
	err := opentelemetry.flush(&tracer)
	_ = received(&busy)
	testing.expect_value(t, err, opentelemetry.Export_Error(opentelemetry.Refused.Refused))

	collector: Collector
	defer strings.builder_destroy(&collector.request)
	tracer.endpoint = listen(t, &collector)
	testing.expect_value(t, opentelemetry.flush(&tracer), nil)
	spans := spans_of(t, received(&collector))
	testing.expect(t, "one" in spans)
	testing.expect_value(t, len(tracer.ended), 0)
}
