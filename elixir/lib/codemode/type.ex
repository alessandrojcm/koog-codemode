defmodule Codemode.Type do
  @moduledoc """
  The types of tools' arguments and results, and of program inputs: what the LLM reads as TypeScript, what arguments
  are checked against, and what a tool's JSON Schema says.

  | Type | TypeScript |
  |---|---|
  | `:string`, `:boolean`, `:null` | the same |
  | `:number`, `:integer` | `number` |
  | `:unknown` | `unknown`, which matches anything |
  | `{:enum, ["a", "b"]}` | `"a" \\| "b"` |
  | `{:list, type}` | `Array<type>` |
  | `{:map, type}` | `Record<string, type>` |
  | `{:union, [type]}` | `type \\| type` |
  | `{:object, fields}` | `{ name: type, other?: type }` |

  Fields are a keyword list, or a list of tuples with string names: `[id: :string, note: {:string, optional: true}]`. A
  field's options are `:optional` and `:description`.
  """

  @type t ::
          :string
          | :boolean
          | :null
          | :number
          | :integer
          | :unknown
          | {:enum, [String.t()]}
          | {:list, t()}
          | {:map, t()}
          | {:union, [t()]}
          | {:object, fields()}

  @type fields :: [{atom() | String.t(), t() | {t(), keyword()}}]

  defmodule Field do
    @moduledoc "A field of an object type, or a parameter of a tool."
    @enforce_keys [:name, :type]
    defstruct [:name, :type, description: "", optional: false]

    @type t :: %__MODULE__{
            name: String.t(),
            type: Codemode.Type.t(),
            description: String.t(),
            optional: boolean()
          }
  end

  @scalars [:string, :boolean, :null, :number, :integer, :unknown]

  # Objects nested deeper than this in a result are only `object`, so that one tool with a large result doesn't crowd
  # out the rest of the description.
  @max_depth 3
  @max_quoted_chars 40

  @doc "`fields` as `Codemode.Type.Field`s. Raises `ArgumentError` if one has no valid type."
  @spec fields(fields()) :: [Field.t()]
  def fields(fields) do
    Enum.map(fields, fn
      {name, {type, opts}} when is_list(opts) and type not in [:list, :map, :enum, :union, :object] ->
        field(name, type, Keyword.validate!(opts, optional: false, description: ""))

      {name, type} ->
        field(name, type, [])
    end)
  end

  defp field(name, type, opts), do: struct!(%Field{name: to_string(name), type: validate!(type)}, opts)

  @doc "Returns `type`, or raises `ArgumentError` if it isn't one."
  @spec validate!(t()) :: t()
  def validate!(type) when type in @scalars, do: type
  def validate!({kind, item} = type) when kind in [:list, :map], do: validate!(item) && type

  def validate!({:union, [_ | _] = types} = type) do
    Enum.each(types, &validate!/1)
    type
  end

  def validate!({:object, fields} = type) when is_list(fields) do
    fields(fields)
    type
  end

  def validate!({:enum, [_ | _] = values} = type) do
    if Enum.all?(values, &is_binary/1), do: type, else: raise(ArgumentError, "not an enum of strings: #{inspect(type)}")
  end

  def validate!(other), do: raise(ArgumentError, "not a type: #{inspect(other)}")

  @doc "The type as TypeScript, as the LLM reads an argument's."
  @spec typescript(t()) :: String.t()
  def typescript(type), do: typescript(type, :infinity)

  @doc "A result's type as TypeScript: objects more than three deep are only `object`."
  @spec result_typescript(t()) :: String.t()
  def result_typescript(type), do: typescript(type, @max_depth)

  defp typescript(type, _depth) when type in [:number, :integer], do: "number"
  defp typescript(type, _depth) when type in @scalars, do: Atom.to_string(type)
  defp typescript({:enum, values}, _depth), do: Enum.map_join(values, " | ", &JSON.encode!/1)
  defp typescript({:list, item}, depth), do: "Array<#{typescript(item, depth)}>"
  defp typescript({:map, value}, depth), do: "Record<string, #{typescript(value, depth)}>"
  defp typescript({:union, types}, depth), do: Enum.map_join(types, " | ", &typescript(&1, depth))
  defp typescript({:object, _fields}, 0), do: "object"
  defp typescript({:object, []}, _depth), do: "{}"

  defp typescript({:object, fields}, depth) do
    inner = if depth == :infinity, do: depth, else: depth - 1
    "{ #{fields |> fields() |> Enum.map_join(", ", &field_typescript(&1, inner))} }"
  end

  @doc "`name: type`, or `name?: type`."
  @spec field_typescript(Field.t(), non_neg_integer() | :infinity) :: String.t()
  def field_typescript(field, depth \\ :infinity) do
    "#{field.name}#{if field.optional, do: "?"}: #{typescript(field.type, depth)}"
  end

  @doc """
  Where decoded JSON `value`, at `path`, doesn't match `type`; empty if it does. A field an object type doesn't have is
  a mismatch, unless `extra` is `:ignore`.
  """
  @spec mismatches(t(), term(), String.t(), :refuse | :ignore) :: [String.t()]
  def mismatches(type, value, path, extra \\ :refuse)

  def mismatches({:list, item}, value, path, extra) when is_list(value) do
    value
    |> Enum.with_index()
    |> Enum.flat_map(fn {element, index} -> mismatches(item, element, "#{path}[#{index}]", extra) end)
  end

  def mismatches({:map, item}, value, path, extra) when is_map(value) do
    Enum.flat_map(value, fn {key, element} -> mismatches(item, element, "#{path}.#{key}", extra) end)
  end

  def mismatches({:object, fields} = type, value, path, extra) when is_map(value) do
    fields = fields(fields)

    field_mismatches(fields, value, "#{path}.", extra) ++
      if extra == :ignore,
        do: [],
        else: for(name <- unknown(fields, value), do: ~s|"#{path}.#{name}" is not a field of #{typescript(type)}|)
  end

  def mismatches({:union, types} = type, value, path, extra) do
    if Enum.any?(types, &(mismatches(&1, value, path, extra) == [])), do: [], else: [wrong_type(type, value, path)]
  end

  def mismatches(type, value, path, _extra) do
    if accepts?(type, value), do: [], else: [wrong_type(type, value, path)]
  end

  @doc "How `value`'s `fields` are missing or mistyped, each named with `prefix`."
  @spec field_mismatches([Field.t()], map(), String.t(), :refuse | :ignore) :: [String.t()]
  def field_mismatches(fields, value, prefix, extra \\ :refuse) do
    Enum.flat_map(fields, fn %Field{name: name} = field ->
      case value do
        %{^name => element} -> mismatches(field.type, element, prefix <> field.name, extra)
        _missing when field.optional -> []
        _missing -> [~s|"#{prefix}#{field.name}" is missing (#{typescript(field.type)})|]
      end
    end)
  end

  @doc "The keys of `value` that none of `fields` names, sorted."
  @spec unknown([Field.t()], map()) :: [String.t()]
  def unknown(fields, value), do: Enum.sort(Map.keys(value) -- Enum.map(fields, & &1.name))

  defp accepts?(:unknown, _value), do: true
  defp accepts?(:string, value), do: is_binary(value)
  defp accepts?(:boolean, value), do: is_boolean(value)
  defp accepts?(:null, value), do: is_nil(value)
  defp accepts?(:number, value), do: is_number(value)
  defp accepts?(:integer, value), do: is_integer(value) or (is_float(value) and trunc(value) == value)
  defp accepts?({:enum, values}, value), do: value in values
  defp accepts?(_structured, _value), do: false

  defp wrong_type(type, value, path) do
    expected = if type == :integer, do: "an integer", else: typescript(type)
    json = Codemode.Json.encode_ordered!(value)
    shown = if String.length(json) > @max_quoted_chars, do: String.slice(json, 0, @max_quoted_chars) <> "…", else: json
    ~s|"#{path}" must be #{expected}, got #{shown} (#{js_type(value)})|
  end

  defp js_type(nil), do: "null"
  defp js_type(value) when is_boolean(value), do: "boolean"
  defp js_type(value) when is_number(value), do: "number"
  defp js_type(value) when is_binary(value), do: "string"
  defp js_type(value) when is_list(value), do: "array"
  defp js_type(value) when is_map(value), do: "object"

  @doc "The type as JSON Schema."
  @spec json_schema(t()) :: map()
  def json_schema(:unknown), do: %{}
  def json_schema(type) when type in @scalars, do: %{"type" => Atom.to_string(type)}
  def json_schema({:enum, values}), do: %{"type" => "string", "enum" => values}
  def json_schema({:list, item}), do: %{"type" => "array", "items" => json_schema(item)}
  def json_schema({:map, value}), do: %{"type" => "object", "additionalProperties" => json_schema(value)}
  def json_schema({:union, types}), do: %{"anyOf" => Enum.map(types, &json_schema/1)}
  def json_schema({:object, fields}), do: fields |> fields() |> object_schema()

  @doc "The JSON Schema of an object with `fields`."
  @spec object_schema([Field.t()]) :: map()
  def object_schema(fields) do
    properties =
      Map.new(fields, fn field ->
        schema = json_schema(field.type)
        {field.name, if(field.description == "", do: schema, else: Map.put(schema, "description", field.description))}
      end)

    %{
      "type" => "object",
      "properties" => properties,
      "required" => for(field <- fields, not field.optional, do: field.name),
      "additionalProperties" => false
    }
  end
end
