#+private
package codemode

import "core:encoding/json"
import "core:slice"
import "core:strings"

// JSON as text: a program's value is shown to the LLM and journaled as the program wrote it, its keys in order and its
// numbers digit for digit, which decoding it would lose. These take text that is valid JSON.

Entry :: struct {
	key, value: string,
}

skip_space :: proc(text: string, at: int) -> int {
	at := at
	for at < len(text) && strings.index_byte(" \t\r\n", text[at]) >= 0 {
		at += 1
	}
	return at
}

// Where the value that starts at `at` ends.
skip_value :: proc(text: string, at: int) -> int {
	at, depth := at, 0
	for at < len(text) {
		switch text[at] {
		case '"':
			at += 1
			for at < len(text) && text[at] != '"' {
				at += 2 if text[at] == '\\' else 1
			}
			at += 1
			if depth == 0 {
				return at
			}
		case '{', '[':
			depth += 1
			at += 1
		case '}', ']':
			if depth == 0 {
				return at
			}
			depth -= 1
			at += 1
			if depth == 0 {
				return at
			}
		case ',', ' ', '\t', '\r', '\n':
			if depth == 0 {
				return at
			}
			at += 1
		case:
			at += 1
		}
	}
	return at
}

array_items :: proc(text: string) -> []string {
	items := make([dynamic]string, context.temp_allocator)
	at := skip_space(text, skip_space(text, 0) + 1)
	for at < len(text) && text[at] != ']' {
		end := skip_value(text, at)
		append(&items, text[at:end])
		at = skip_space(text, end)
		if at < len(text) && text[at] == ',' {
			at = skip_space(text, at + 1)
		}
	}
	return items[:]
}

object_entries :: proc(text: string) -> []Entry {
	entries := make([dynamic]Entry, context.temp_allocator)
	at := skip_space(text, skip_space(text, 0) + 1)
	for at < len(text) && text[at] == '"' {
		key_end := skip_value(text, at)
		key := unquote(text[at:key_end])
		start := skip_space(text, skip_space(text, key_end) + 1)
		end := skip_value(text, start)
		append(&entries, Entry{key, text[start:end]})
		at = skip_space(text, end)
		if at < len(text) && text[at] == ',' {
			at = skip_space(text, at + 1)
		}
	}
	return entries[:]
}

// The value of `key`, or "" if there is none.
entry :: proc(entries: []Entry, key: string) -> string {
	for e in entries {
		if e.key == key {
			return e.value
		}
	}
	return ""
}

// The text of a JSON string, or "" for anything else.
unquote :: proc(text: string) -> string {
	value, err := json.parse_string(text, allocator = context.temp_allocator)
	decoded, _ := value.(json.String)
	return decoded if err == nil else ""
}

is_json :: proc(text: string) -> bool {
	return json.is_valid(transmute([]byte)text)
}

// `text` if it is JSON, or else `text` as a JSON string: a journal written by hand may hold anything.
json_or_string :: proc(text: string) -> string {
	return text if is_json(text) else quote(text)
}

// `text` without spaces, and with every object's keys sorted: the same for equal values on every node.
canonical :: proc(b: ^strings.Builder, text: string) {
	at := skip_space(text, 0)
	switch text[at] {
	case '{':
		entries := object_entries(text)
		slice.sort_by(entries, proc(a, b: Entry) -> bool {return a.key < b.key})
		strings.write_byte(b, '{')
		for e, i in entries {
			strings.write_string(b, "," if i > 0 else "")
			write_json_string(b, e.key)
			strings.write_byte(b, ':')
			canonical(b, e.value)
		}
		strings.write_byte(b, '}')
	case '[':
		strings.write_byte(b, '[')
		for item, i in array_items(text) {
			strings.write_string(b, "," if i > 0 else "")
			canonical(b, item)
		}
		strings.write_byte(b, ']')
	case:
		strings.write_string(b, text[at:skip_value(text, at)])
	}
}
