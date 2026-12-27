package codemode

import "base:runtime"
import "core:encoding/json"
import "core:fmt"
import "core:math"
import "core:reflect"
import "core:slice"
import "core:strings"

// What the LLM reads about a tool, and what its arguments are checked against, come from Odin types:
//
//	Invoice :: struct {
//		customer: string        `about:"Who to charge."`,
//		cents:    int           `json:"amount"`,
//		note:     Maybe(string),
//	}
//
// is `{ customer: string, amount: number, note?: string }`. A field is named by its `json` tag, as `core:encoding/json`
// does, described by its `about` tag, and optional if it is a `Maybe`. Enums are their names, slices and arrays
// `Array<…>`, maps `Record<string, …>`, and `json.Value` is `unknown`.

// Objects nested deeper than this in a result are only `object`, so that one large result doesn't crowd out the rest.
@(private)
RESULT_DEPTH :: 3

@(private)
MAX_QUOTED_RUNES :: 40

@(private)
Field :: struct {
	name, about: string,
	type:        typeid,
	optional:    bool,
}

@(private)
fields_of :: proc(type: typeid) -> []Field {
	fields := make([dynamic]Field, context.temp_allocator)
	for field in reflect.struct_fields_zipped(type) {
		name := field.name
		if tag, ok := reflect.struct_tag_lookup(field.tag, "json"); ok {
			tag = strings.split_iterator(&tag, ",") or_else ""
			if tag == "-" {
				continue
			}
			if tag != "" {
				name = tag
			}
		}
		inner, optional := maybe_of(field.type.id)
		about := reflect.struct_tag_get(field.tag, "about")
		append(&fields, Field{name, about, inner, optional})
	}
	return fields[:]
}

// The `T` of a `Maybe(T)`.
@(private)
maybe_of :: proc(type: typeid) -> (inner: typeid, optional: bool) {
	if type != json.Value {
		info := runtime.type_info_base(type_info_of(type))
		if u, ok := info.variant.(^runtime.Type_Info_Union); ok && len(u.variants) == 1 && !u.no_nil {
			return u.variants[0].id, true
		}
	}
	return type, false
}

@(private)
Shape :: union {
	Scalar,
	List,
	Dictionary,
	Object,
	Names,
	Either,
}

@(private)
Scalar :: enum {
	Unknown,
	Null,
	Boolean,
	Number,
	Integer,
	String,
}
@(private)
List :: struct {
	item: typeid,
}
@(private)
Dictionary :: struct {
	value: typeid,
}
@(private)
Object :: struct {
	type: typeid,
}
@(private)
Names :: distinct []string
@(private)
Either :: distinct []^runtime.Type_Info

@(private)
shape_of :: proc(type: typeid) -> Shape {
	if type == json.Value || type == nil {
		return .Unknown
	}
	#partial switch v in runtime.type_info_base(type_info_of(type)).variant {
	case ^runtime.Type_Info_Integer:
		return .Integer
	case ^runtime.Type_Info_Float:
		return .Number
	case ^runtime.Type_Info_Boolean:
		return .Boolean
	case ^runtime.Type_Info_String:
		return .String
	case ^runtime.Type_Info_Slice:
		return List{v.elem.id}
	case ^runtime.Type_Info_Dynamic_Array:
		return List{v.elem.id}
	case ^runtime.Type_Info_Array:
		return List{v.elem.id}
	case ^runtime.Type_Info_Map:
		return Dictionary{v.value.id}
	case ^runtime.Type_Info_Enum:
		return Names(v.names)
	case ^runtime.Type_Info_Struct:
		return Object{type}
	case ^runtime.Type_Info_Union:
		return Either(v.variants)
	}
	fmt.panicf("%v has no JSON shape a program could use", type)
}

@(private)
write_type :: proc(b: ^strings.Builder, type: typeid, depth := max(int)) {
	inner, optional := maybe_of(type)
	if optional {
		write_type(b, inner, depth)
		strings.write_string(b, " | null")
		return
	}
	switch shape in shape_of(type) {
	case Scalar:
		switch shape {
		case .Unknown:
			strings.write_string(b, "unknown")
		case .Null:
			strings.write_string(b, "null")
		case .Boolean:
			strings.write_string(b, "boolean")
		case .Number, .Integer:
			strings.write_string(b, "number")
		case .String:
			strings.write_string(b, "string")
		}
	case List:
		strings.write_string(b, "Array<")
		write_type(b, shape.item, depth)
		strings.write_string(b, ">")
	case Dictionary:
		strings.write_string(b, "Record<string, ")
		write_type(b, shape.value, depth)
		strings.write_string(b, ">")
	case Names:
		for name, i in shape {
			strings.write_string(b, " | " if i > 0 else "")
			write_json_string(b, name)
		}
	case Either:
		for variant, i in shape {
			strings.write_string(b, " | " if i > 0 else "")
			write_type(b, variant.id, depth)
		}
	case Object:
		if depth == 0 {
			strings.write_string(b, "object")
			return
		}
		write_fields(b, fields_of(type), depth if depth == max(int) else depth - 1)
	}
}

@(private)
write_fields :: proc(b: ^strings.Builder, fields: []Field, depth := max(int)) {
	if len(fields) == 0 {
		strings.write_string(b, "{}")
		return
	}
	strings.write_string(b, "{ ")
	for field, i in fields {
		strings.write_string(b, ", " if i > 0 else "")
		strings.write_string(b, field.name)
		strings.write_string(b, "?: " if field.optional else ": ")
		write_type(b, field.type, depth)
	}
	strings.write_string(b, " }")
}

@(private)
typescript :: proc(type: typeid, depth := max(int)) -> string {
	b := strings.builder_make(context.temp_allocator)
	write_type(&b, type, depth)
	return strings.to_string(b)
}

// ---------- JSON Schema, for LLM APIs ----------

@(private)
write_schema :: proc(b: ^strings.Builder, type: typeid, about := "") {
	strings.write_string(b, "{")
	inner, optional := maybe_of(type)
	if optional {
		strings.write_string(b, `"anyOf":[`)
		write_schema(b, inner)
		strings.write_string(b, `,{"type":"null"}]`)
	} else {
		switch shape in shape_of(type) {
		case Scalar:
			@(static, rodata)
			names := [Scalar]string {
				.Unknown = "",
				.Null    = "null",
				.Boolean = "boolean",
				.Number  = "number",
				.Integer = "integer",
				.String  = "string",
			}
			if shape != .Unknown {
				fmt.sbprintf(b, `"type":"%s"`, names[shape])
			}
		case List:
			strings.write_string(b, `"type":"array","items":`)
			write_schema(b, shape.item)
		case Dictionary:
			strings.write_string(b, `"type":"object","additionalProperties":`)
			write_schema(b, shape.value)
		case Names:
			strings.write_string(b, `"type":"string","enum":[`)
			for name, i in shape {
				strings.write_string(b, "," if i > 0 else "")
				write_json_string(b, name)
			}
			strings.write_string(b, "]")
		case Either:
			strings.write_string(b, `"anyOf":[`)
			for variant, i in shape {
				strings.write_string(b, "," if i > 0 else "")
				write_schema(b, variant.id)
			}
			strings.write_string(b, "]")
		case Object:
			fields := fields_of(type)
			strings.write_string(b, `"type":"object","properties":{`)
			for field, i in fields {
				strings.write_string(b, "," if i > 0 else "")
				write_json_string(b, field.name)
				strings.write_string(b, ":")
				write_schema(b, field.type, field.about)
			}
			strings.write_string(b, `},"required":[`)
			first := true
			for field in fields {
				if field.optional {
					continue
				}
				strings.write_string(b, "" if first else ",")
				write_json_string(b, field.name)
				first = false
			}
			strings.write_string(b, `],"additionalProperties":false`)
		}
	}
	if about != "" {
		if b.buf[len(b.buf) - 1] != '{' {
			strings.write_string(b, ",")
		}
		strings.write_string(b, `"description":`)
		write_json_string(b, about)
	}
	strings.write_string(b, "}")
}

// ---------- Checking values ----------

@(private)
Extra :: enum {
	Refuse,
	Ignore,
}

// Appends how `value`, at `path`, doesn't match `type`, in the terms of the type as the LLM reads it.
@(private)
mismatches :: proc(found: ^[dynamic]string, type: typeid, value: json.Value, path: string, extra: Extra) {
	inner, optional := maybe_of(type)
	if optional {
		if !is_null(value) {
			mismatches(found, inner, value, path, extra)
		}
		return
	}
	accepted := false
	switch shape in shape_of(type) {
	case Scalar:
		switch shape {
		case .Unknown:
			accepted = true
		case .Null:
			accepted = is_null(value)
		case .Boolean:
			_, accepted = value.(json.Boolean)
		case .String:
			_, accepted = value.(json.String)
		case .Number:
			_, accepted = value.(json.Float)
		case .Integer:
			number, is_number := value.(json.Float)
			accepted = is_number && math.floor(number) == number
			if low, high := integer_range(type); accepted && (number < low || number > high) {
				append(found, fmt.tprintf(`"%s" must be from %.0f to %.0f, got %s`, path, low, high, quoted(value)))
				return
			}
		}
	case Names:
		if name, ok := value.(json.String); ok {
			accepted = slice.contains(([]string)(shape), name)
		}
	case List:
		if items, ok := value.(json.Array); ok {
			for item, i in items {
				mismatches(found, shape.item, item, fmt.tprintf("%s[%d]", path, i), extra)
			}
			return
		}
	case Dictionary:
		if entries, ok := value.(json.Object); ok {
			for key in sorted_keys(entries) {
				mismatches(found, shape.value, entries[key], fmt.tprintf("%s.%s", path, key), extra)
			}
			return
		}
	case Either:
		for variant in shape {
			tried := make([dynamic]string, context.temp_allocator)
			mismatches(&tried, variant.id, value, path, extra)
			if len(tried) == 0 {
				return
			}
		}
	case Object:
		if object, ok := value.(json.Object); ok {
			field_mismatches(found, type, object, fmt.tprintf("%s.", path), extra)
			if extra == .Refuse {
				for name in unknown_fields(type, object) {
					append(found, fmt.tprintf(`"%s.%s" is not a field of %s`, path, name, typescript(type)))
				}
			}
			return
		}
	}
	if !accepted {
		scalar, _ := shape_of(type).(Scalar)
		expected := "an integer" if scalar == .Integer else typescript(type)
		append(found, fmt.tprintf(`"%s" must be %s, got %s (%s)`, path, expected, quoted(value), js_type(value)))
	}
}

// The integers of `type` that a JavaScript number holds exactly.
@(private)
integer_range :: proc(type: typeid) -> (low, high: f64) {
	SAFE :: 1 << 53
	info := runtime.type_info_base(type_info_of(type))
	signed := info.variant.(^runtime.Type_Info_Integer).signed
	bits := uint(info.size * 8)
	if signed {
		half := math.pow(2, f64(bits - 1))
		return max(-half, -SAFE), min(half - 1, SAFE)
	}
	return 0, min(math.pow(2, f64(bits)) - 1, SAFE)
}

@(private)
field_mismatches :: proc(found: ^[dynamic]string, type: typeid, object: json.Object, prefix: string, extra: Extra) {
	for field in fields_of(type) {
		path := fmt.tprintf("%s%s", prefix, field.name)
		if value, ok := object[field.name]; ok {
			if !(field.optional && is_null(value)) {
				mismatches(found, field.type, value, path, extra)
			}
		} else if !field.optional {
			append(found, fmt.tprintf(`"%s" is missing (%s)`, path, typescript(field.type)))
		}
	}
}

@(private)
unknown_fields :: proc(type: typeid, object: json.Object) -> []string {
	unknown := make([dynamic]string, context.temp_allocator)
	fields := fields_of(type)
	outer: for name in sorted_keys(object) {
		for field in fields {
			if field.name == name {
				continue outer
			}
		}
		append(&unknown, name)
	}
	return unknown[:]
}

@(private)
sorted_keys :: proc(object: json.Object) -> []string {
	keys := make([dynamic]string, 0, len(object), context.temp_allocator)
	for key in object {
		append(&keys, key)
	}
	slice.sort(keys[:])
	return keys[:]
}

@(private)
quoted :: proc(value: json.Value) -> string {
	data, _ := json.marshal(value, {sort_maps_by_key = true}, context.temp_allocator)
	text := string(data)
	if strings.rune_count(text) <= MAX_QUOTED_RUNES {
		return text
	}
	return fmt.tprintf("%s…", strings.cut(text, 0, MAX_QUOTED_RUNES))
}

@(private)
is_null :: proc(value: json.Value) -> bool {
	_, null := value.(json.Null)
	return null || value == nil
}

@(private)
js_type :: proc(value: json.Value) -> string {
	switch v in value {
	case json.Null:
		return "null"
	case json.Boolean:
		return "boolean"
	case json.Integer, json.Float:
		return "number"
	case json.String:
		return "string"
	case json.Array:
		return "array"
	case json.Object:
		return "object"
	}
	return "null"
}

// Writes `text` as a JSON string, each byte that isn't UTF-8 replaced by U+FFFD.
@(private)
write_json_string :: proc(b: ^strings.Builder, text: string) {
	strings.write_byte(b, '"')
	for r in text {
		switch r {
		case '"':
			strings.write_string(b, `\"`)
		case '\\':
			strings.write_string(b, `\\`)
		case '\n':
			strings.write_string(b, `\n`)
		case '\r':
			strings.write_string(b, `\r`)
		case '\t':
			strings.write_string(b, `\t`)
		case 0 ..< 0x20:
			fmt.sbprintf(b, `\u%04x`, int(r))
		case:
			strings.write_rune(b, r)
		}
	}
	strings.write_byte(b, '"')
}

// `text` as a JSON string, for stores whose text can't hold everything: JSON escapes a NUL.
quote :: proc(text: string, allocator := context.temp_allocator) -> string {
	b := strings.builder_make(allocator)
	write_json_string(&b, text)
	return strings.to_string(b)
}
