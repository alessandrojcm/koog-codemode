package codemode

import "base:runtime"
import "core:encoding/json"
import "core:fmt"
import "core:mem"
import "core:mem/virtual"
import "core:slice"
import "core:strings"
import "core:sync"
import "core:thread"

import "../internal"

// A small agent loop in code mode: ask the LLM, run the programs it writes, send back their results, until it answers.
//
//	agent := codemode.Agent{mode = mode, chat = {ask = ask_my_llm}, system = "You are a calculator."}
//	answer, err := codemode.run_agent(agent, "What is 2 + 3 * 4?")
//
// It knows no LLM API: `chat` asks one. The calls of one response run at the same time.
Agent :: struct {
	mode:        Code_Mode,
	chat:        Chat,
	system:      string,
	// How often the LLM may be asked; 0 is 50.
	max_turns:   int,
	// Tools the LLM may call directly, besides the code-mode tool.
	tools:       []Tool,
	// If set, the first program whose value has this type ends the run with that value, not restated by the LLM; a text
	// answer gets a reminder instead. `run_agent_as` sets it.
	output:      typeid,
	// They go together. The conversation is saved after each step, so that a later attempt of the session goes on from
	// there, with the same tool-call ids, and its unfinished program replays its journal.
	durable:     Maybe(Durable),
	checkpoints: Maybe(Checkpoint_Store),
}

// An LLM.
Chat :: struct {
	data: rawptr,
	// Gives the LLM's answer to `request`, in `allocator`. An error, such as `failure(.Chat, ...)`, ends the attempt.
	ask:  proc(data: rawptr, request: Request, allocator: mem.Allocator) -> (Response, Error),
}

Request :: struct {
	messages:   []Message,
	tools:      []Definition,
	session_id: string,
}

Response :: struct {
	content:    string,
	tool_calls: []Tool_Call,
}

Role :: enum {
	System,
	User,
	Assistant,
	Tool,
}

Message :: struct {
	role:         Role,
	content:      string,
	// Of the assistant.
	tool_calls:   []Tool_Call,
	// Of a tool: the call it answers, and whether that failed.
	tool_call_id: string,
	is_error:     bool,
}

Tool_Call :: struct {
	id, name:       string,
	arguments_json: string,
}

// The arguments of a code-mode call that runs `code`, as an LLM writes them.
program_arguments :: proc(code: string, allocator := context.allocator) -> string {
	b := strings.builder_make(allocator)
	strings.write_string(&b, `{"code":`)
	write_json_string(&b, code)
	strings.write_string(&b, "}")
	return strings.to_string(b)
}

@(private)
Session :: struct {
	agent:       Agent,
	attempt:     Attempt,
	input:       any,
	allocator:   mem.Allocator,
	definitions: []Definition,
	messages:    [dynamic]Message,
	turns:       int,
	output:      Maybe(string),
}

// Runs a session on `input` and returns the LLM's last text, or the JSON of the value if `agent.output` is set. An error
// is what ended it, such as the one `chat` returned.
//
// `input` is the user's message, or any value, which the user's message then holds as JSON; `Input`s get it.
// `attempt` is what a supervisor gave; without a session id, the session gets a random one.
run_agent :: proc(
	agent: Agent,
	input: any,
	attempt := Attempt{},
	allocator := context.allocator,
) -> (
	output: string,
	err: Error,
) {
	if (agent.durable == nil) != (agent.checkpoints == nil) {
		return "", failure(
			.Setup,
			"a durable agent needs both `durable` and `checkpoints`: without checkpoints a later attempt asks the LLM " +
			"again, gets new tool-call ids, and replays no journal",
		)
	}
	arena: virtual.Arena
	if virtual.arena_init_growing(&arena) != nil {
		return "", failure(.Died, "out of memory")
	}
	defer virtual.arena_destroy(&arena)
	output, err = run_session(virtual.arena_allocator(&arena), agent, input, attempt, allocator)
	return output, clone_error(err, context.temp_allocator)
}

// Runs the session with `arena` for what it needs. An error's message is there too: what is in the temporary allocator is
// freed on return.
@(private)
run_session :: proc(
	arena: mem.Allocator,
	agent: Agent,
	input: any,
	attempt: Attempt,
	allocator: mem.Allocator,
) -> (
	output: string,
	err: Error,
) {
	runtime.DEFAULT_TEMP_ALLOCATOR_TEMP_GUARD(ignore = allocator == context.temp_allocator)
	s := Session {
		agent     = agent,
		attempt   = attempt,
		input     = input,
		allocator = arena,
	}
	if s.attempt.session_id == "" {
		s.attempt.session_id = strings.concatenate({"ses_", random_hex(16)}, s.allocator)
	}
	s.messages.allocator = s.allocator
	s.definitions = make([]Definition, len(agent.tools) + 1, s.allocator)
	s.definitions[0] = definition(agent.mode, s.allocator)
	for t, i in agent.tools {
		s.definitions[i + 1] = tool_definition(t, s.allocator)
	}

	if failed := converse(&s); failed != nil {
		return "", clone_error(failed, arena)
	}
	return strings.clone(s.output.?, allocator), nil
}

// `run_agent` for a typed output: the first value of type `T` that a program returns. It is in `allocator`.
run_agent_as :: proc(
	$T: typeid,
	agent: Agent,
	input: any,
	attempt := Attempt{},
	allocator := context.allocator,
) -> (
	output: T,
	err: Error,
) {
	agent := agent
	agent.output = T
	text := run_agent(agent, input, attempt, context.temp_allocator) or_return
	if e := json.unmarshal_string(text, &output, allocator = allocator); e != nil {
		return {}, failure(.Chat, "the output could not be read: %v", e)
	}
	return output, nil
}

@(private)
converse :: proc(s: ^Session) -> Error {
	restored := false
	if store, ok := s.agent.checkpoints.?; ok {
		epoch := s.attempt.epoch.? or_else 0
		saved := store.claim(store.data, s.attempt.session_id, epoch, s.allocator) or_return
		if text, found := saved.?; found {
			messages, readable := messages_from_json(text, s.allocator)
			if !readable {
				return failure(.Setup, "session %s's checkpoint is not one this library can read", s.attempt.session_id)
			}
			append(&s.messages, ..messages)
			restored = true
		}
	}
	if restored {
		resume(s) or_return
	} else {
		if s.agent.system != "" {
			append(&s.messages, Message{role = .System, content = s.agent.system})
		}
		append(&s.messages, Message{role = .User, content = input_text(s) or_return})
	}

	most := s.agent.max_turns if s.agent.max_turns > 0 else 50
	for s.output == nil {
		if s.turns >= most {
			return failure(.Chat, "session %s got no answer within its %d turns", s.attempt.session_id, most)
		}
		if stopping(s.attempt.stop) {
			return failure(.Died, "session %s was told to stop", s.attempt.session_id)
		}
		request := Request{s.messages[:], s.definitions, s.attempt.session_id}
		response := s.agent.chat.ask(s.agent.chat.data, request, s.allocator) or_return
		s.turns += 1
		append(&s.messages, Message{role = .Assistant, content = response.content, tool_calls = response.tool_calls})
		checkpoint(s) or_return
		answered(s) or_return
	}
	return nil
}

@(private)
input_text :: proc(s: ^Session) -> (text: string, err: Error) {
	if message, is_text := s.input.(string); is_text {
		return message, nil
	}
	data, e := json.marshal(s.input, JSON_OPTIONS, s.allocator)
	if e != nil {
		return "", failure(.Setup, "the agent's input can't be written as JSON: %v", e)
	}
	return string(data), nil
}

// Goes on from a checkpoint, up to where the LLM is to be asked.
@(private)
resume :: proc(s: ^Session) -> Error {
	for message in s.messages {
		s.turns += 1 if message.role == .Assistant else 0
	}
	if len(s.messages) > 0 && s.messages[len(s.messages) - 1].role == .Assistant {
		return answered(s)
	}
	if s.agent.output == nil {
		return nil
	}
	// The last step was tools' results. If they held the output, replaying the programs' recorded results finds it.
	#reverse for message, i in s.messages {
		if message.role == .Tool {
			continue
		}
		if message.role == .Assistant && i < len(s.messages) - 1 {
			programs := make([dynamic]Tool_Call, s.allocator)
			for call in message.tool_calls {
				if call.name == mode_name(s.agent.mode) {
					append(&programs, call)
				}
			}
			run_calls(s, programs[:]) or_return
		}
		break
	}
	return nil
}

// Acts on the LLM's last message.
@(private)
answered :: proc(s: ^Session) -> Error {
	response := s.messages[len(s.messages) - 1]
	if len(response.tool_calls) == 0 {
		if s.agent.output == nil {
			s.output = response.content
			return nil
		}
		type := ""
		if s.agent.output != json.Value {
			type = fmt.tprintf(", of type `%s`", typescript(s.agent.output))
		}
		reminder := fmt.aprintf(
			"Do the task by calling %s, not in text: the value its program returns is the task's result%s.",
			mode_name(s.agent.mode),
			type,
			allocator = s.allocator,
		)
		append(&s.messages, Message{role = .User, content = reminder})
		return nil
	}
	check_ids(s, response.tool_calls) or_return
	results := run_calls(s, response.tool_calls) or_return
	append(&s.messages, ..results)
	// The output is in the programs' results; if this attempt dies here, `resume` finds it in them again.
	return checkpoint(s)
}

// A program's run id is made from its call's id, so a repeated one would get the other call's result.
@(private)
check_ids :: proc(s: ^Session, calls: []Tool_Call) -> Error {
	if s.agent.durable == nil {
		return nil
	}
	for call in calls {
		if call.id == "" {
			return failure(.Setup, "a durable agent needs tool-call ids: the LLM gave a %s call none", call.name)
		}
		used := 0
		for message in s.messages {
			for other in message.tool_calls {
				used += 1 if other.id == call.id else 0
			}
		}
		if used > 1 {
			return failure(
				.Setup,
				"a durable agent needs tool-call ids unique within a session: the %s call %q has another's (code mode is %s)",
				call.name,
				call.id,
				mode_name(s.agent.mode),
			)
		}
	}
	return nil
}

@(private)
Step :: struct {
	session: ^Session,
	mutex:   sync.Mutex,
	// What the first call that can't go on failed with. It stops the others.
	err:     Error,
	stop:    Stop,
}

@(private)
Step_Call :: struct {
	step:    ^Step,
	call:    Tool_Call,
	message: Message,
	// The program's value, if it is the session's output.
	output:  Maybe(string),
}

// Runs `calls` at the same time, and returns the messages that answer them. Sets `s.output` if one gave it.
@(private)
run_calls :: proc(s: ^Session, calls: []Tool_Call) -> (messages: []Message, err: Error) {
	step := Step {
		session = s,
		stop = {outer = s.attempt.stop},
	}
	work := make([]Step_Call, len(calls), s.allocator)
	threads := make([dynamic]^thread.Thread, s.allocator)
	for call, i in calls {
		work[i] = {
			step = &step,
			call = call,
		}
		// The last one runs here.
		if i < len(calls) - 1 {
			if t := internal.start_thread(&work[i], run_call, context, s.allocator); t != nil {
				append(&threads, t)
				continue
			}
		}
		run_call(&work[i])
	}
	for t in threads {
		thread.destroy(t)
	}
	if step.err != nil {
		return nil, step.err
	}
	messages = make([]Message, len(calls), s.allocator)
	for done, i in work {
		messages[i] = done.message
		if s.output == nil {
			s.output = done.output
		}
	}
	return messages, nil
}

@(private)
run_call :: proc(work: ^Step_Call) {
	s, call := work.step.session, work.call
	mode := s.agent.mode
	fail :: proc(work: ^Step_Call, err: Error) {
		sync.mutex_guard(&work.step.mutex)
		if work.step.err == nil {
			work.step.err = clone_error(err, work.step.session.allocator)
		}
		stop(&work.step.stop)
	}
	answer :: proc(work: ^Step_Call, text: string, is_error: bool) {
		work.message = {
			role         = .Tool,
			content      = strings.clone(text, work.step.session.allocator),
			tool_call_id = work.call.id,
			is_error     = is_error,
		}
	}

	if call.name != mode_name(mode) {
		for t in s.agent.tools {
			if t.name == call.name {
				id := call.id if call.id != "" else random_hex(16)
				key := make_run_id(s.attempt.session_id, id, context.temp_allocator)
				origin := Program_Call {
					key    = key,
					run_id = key,
					index  = -1,
					stop   = &work.step.stop,
				}
				result_json, err := observed_call(mode.observer, t, call.arguments_json, origin)
				switch e in err {
				case Failure:
					fail(work, e)
				case string:
					answer(work, clean(e), true)
				case:
					answer(work, clean(result_json), false)
				}
				return
			}
		}
		names := make([dynamic]string, context.temp_allocator)
		append(&names, mode_name(mode))
		for t in s.agent.tools {
			append(&names, t.name)
		}
		all := strings.join(names[:], ", ", context.temp_allocator)
		answer(work, fmt.tprintf("There is no tool %s. The tools are %s.", call.name, all), true)
		return
	}

	arguments, _ := json.parse_string(call.arguments_json, allocator = context.temp_allocator)
	fields, _ := arguments.(json.Object)
	code, has_code := fields["code"].(json.String)
	if !has_code {
		text := fmt.tprintf("%s takes one argument, code: the JavaScript program to run, a string.", call.name)
		answer(work, text, true)
		return
	}
	attempt := s.attempt
	attempt.stop = &work.step.stop
	options := Run_Options {
		call_id = call.id,
		durable = s.agent.durable,
		attempt = attempt,
		input   = s.input,
	}
	result, err := run(mode, code, options, s.allocator)
	if err != nil {
		fail(work, err)
		return
	}
	_, failed := result.(Program_Failure)
	answer(work, render(result, context.temp_allocator), failed)
	if value, ok := result.(Success); ok && s.agent.output != nil {
		if value_problems(value.value_json, s.agent.output) == "" {
			work.output = value.value_json
		}
	}
}

// ---------- Checkpoints ----------

// Where a durable agent keeps its sessions' messages: `memory_checkpoint_store`, the `postgres` package's, or your own.
//
// An attempt claims the session with its epoch before it reads it. From then on an attempt with a lower epoch, which may
// still run on a machine taken for dead, gets `.Fenced_Out` from both. Equal epochs share the session: attempts that
// never overlap all have epoch 0.
Checkpoint_Store :: struct {
	data:   rawptr,
	// Raises the session's epoch to `epoch` and returns its messages as JSON, or nil if it has none.
	claim:  proc(data: rawptr, session_id: string, epoch: i64, allocator: mem.Allocator) -> (Maybe(string), Error),
	// Replaces the session's messages, if `epoch` is still its epoch. Returns once that is durable.
	save:   proc(data: rawptr, session_id: string, epoch: i64, messages_json: string) -> Error,
	// Forgets the session.
	delete: proc(data: rawptr, session_id: string) -> Error,
}

checkpoint_fenced_out :: proc(session_id: string, epoch: i64) -> Error {
	return failure(
		.Fenced_Out,
		"Session %s: epoch %d is fenced out: a later attempt has the session's checkpoint",
		session_id,
		epoch,
	)
}

@(private)
checkpoint :: proc(s: ^Session) -> Error {
	store, durable := s.agent.checkpoints.?
	if !durable {
		return nil
	}
	text := messages_to_json(s.messages[:], context.temp_allocator)
	return store.save(store.data, s.attempt.session_id, s.attempt.epoch.? or_else 0, text)
}

@(private, rodata)
role_names := [Role]string {
	.System    = "system",
	.User      = "user",
	.Assistant = "assistant",
	.Tool      = "tool",
}

// The messages as a checkpoint keeps them, close to the common chat format.
@(private)
messages_to_json :: proc(messages: []Message, allocator: mem.Allocator) -> string {
	b := strings.builder_make(allocator)
	strings.write_byte(&b, '[')
	for message, i in messages {
		fmt.sbprintf(&b, `%s{{"role":"%s","content":`, "," if i > 0 else "", role_names[message.role])
		write_json_string(&b, message.content)
		#partial switch message.role {
		case .Assistant:
			strings.write_string(&b, `,"tool_calls":[`)
			for call, j in message.tool_calls {
				strings.write_string(&b, `,{"id":` if j > 0 else `{"id":`)
				write_json_string(&b, call.id)
				strings.write_string(&b, `,"name":`)
				write_json_string(&b, call.name)
				fmt.sbprintf(&b, `,"arguments":%s}}`, json_or_string(call.arguments_json))
			}
			strings.write_byte(&b, ']')
		case .Tool:
			strings.write_string(&b, `,"tool_call_id":`)
			write_json_string(&b, message.tool_call_id)
			fmt.sbprintf(&b, `,"is_error":%v`, message.is_error)
		}
		strings.write_byte(&b, '}')
	}
	strings.write_byte(&b, ']')
	return strings.to_string(b)
}

@(private)
messages_from_json :: proc(text: string, allocator: mem.Allocator) -> (messages: []Message, ok: bool) {
	if !is_json(text) || !strings.has_prefix(strings.trim_space(text), "[") {
		return
	}
	items := array_items(text)
	messages = make([]Message, len(items), allocator)
	for item, i in items {
		fields := object_entries(item)
		role := slice.linear_search(slice.enumerated_array(&role_names), unquote(entry(fields, "role"))) or_return
		calls := array_items(entry(fields, "tool_calls"))
		messages[i] = {
			role         = Role(role),
			content      = strings.clone(unquote(entry(fields, "content")), allocator),
			tool_call_id = strings.clone(unquote(entry(fields, "tool_call_id")), allocator),
			is_error     = entry(fields, "is_error") == "true",
			tool_calls   = make([]Tool_Call, len(calls), allocator),
		}
		for call, j in calls {
			call_fields := object_entries(call)
			messages[i].tool_calls[j] = {
				id             = strings.clone(unquote(entry(call_fields, "id")), allocator),
				name           = strings.clone(unquote(entry(call_fields, "name")), allocator),
				arguments_json = strings.clone(entry(call_fields, "arguments"), allocator),
			}
		}
	}
	return messages, true
}

@(private)
Memory_Checkpoint :: struct {
	epoch:         i64,
	messages_json: string,
}

memory_checkpoint_store :: proc(s: ^Memory_Store) -> Checkpoint_Store {
	return {
		data = s,
		claim = proc(data: rawptr, session_id: string, epoch: i64, allocator: mem.Allocator) -> (Maybe(string), Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			if session_id not_in s.sessions {
				s.sessions[strings.clone(session_id, s.allocator)] = {}
			}
			session := &s.sessions[session_id]
			if session.epoch > epoch {
				return nil, checkpoint_fenced_out(session_id, epoch)
			}
			session.epoch = epoch
			if session.messages_json == "" {
				return nil, nil
			}
			return strings.clone(session.messages_json, allocator), nil
		},
		save = proc(data: rawptr, session_id: string, epoch: i64, messages_json: string) -> Error {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			session, claimed := &s.sessions[session_id]
			if !claimed || session.epoch != epoch {
				return checkpoint_fenced_out(session_id, epoch)
			}
			delete(session.messages_json, s.allocator)
			session.messages_json = strings.clone(messages_json, s.allocator)
			return nil
		},
		delete = proc(data: rawptr, session_id: string) -> Error {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			if session_id in s.sessions {
				key, session := delete_key(&s.sessions, session_id)
				delete(key, s.allocator)
				delete(session.messages_json, s.allocator)
			}
			return nil
		},
	}
}
