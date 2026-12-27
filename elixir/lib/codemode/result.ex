defmodule Codemode.Result do
  @moduledoc """
  How a program ended: a `Codemode.Result.Success` with its completion value, or a `Codemode.Result.Failure` with the
  error that ended it. `render/1` is what the LLM reads.

  A failure's `:kind` is one of the runtime's (`ParseError`, `ExecutionFailure` for an uncaught exception,
  `TimeoutExceeded` and the other limits' kinds in `Codemode.Limits`, …) or `Abandoned`
  (`Codemode.Durable.Runs.abandon/3`). A newer runtime can add kinds.
  """
  alias Codemode.{Json, Type}

  defmodule Call do
    @moduledoc """
    A tool call that completed before its program failed: its effects took place. `:error` is what the program saw
    thrown, and `nil` if the tool returned `:result_json`.
    """
    @enforce_keys [:tool, :args_json]
    defstruct [:tool, :args_json, :result_json, :error]

    @type t :: %__MODULE__{
            tool: String.t(),
            args_json: String.t(),
            result_json: String.t() | nil,
            error: String.t() | nil
          }

    @doc false
    def new(tool, args_json, {:ok, json}), do: %__MODULE__{tool: tool, args_json: args_json, result_json: json}
    def new(tool, args_json, {:error, message}), do: %__MODULE__{tool: tool, args_json: args_json, error: message}
  end

  defmodule Success do
    @moduledoc "`:value` is the program's value decoded, and `:value_json` as the program wrote it, its keys in order."
    @enforce_keys [:value, :value_json]
    defstruct [:value, :value_json, logs: []]
    @type t :: %__MODULE__{value: term(), value_json: String.t(), logs: [String.t()]}
  end

  defmodule Failure do
    @moduledoc """
    `:limit` names the limit the program went over, if it did. `:calls` are the tool calls that completed, in the order
    they did, so that a rewritten program needn't make them again; for a durable run, its journal's records.
    """
    @enforce_keys [:kind, :message]
    defstruct [:kind, :message, :limit, logs: [], calls: []]

    @type t :: %__MODULE__{
            kind: String.t(),
            message: String.t(),
            limit: String.t() | nil,
            logs: [String.t()],
            calls: [Call.t()]
          }
  end

  @type t :: Success.t() | Failure.t()

  @max_call_chars 300
  @max_calls_chars 4_000

  @doc false
  def success(value_json, logs), do: %Success{value: JSON.decode!(value_json), value_json: value_json, logs: logs}

  @doc """
  What the LLM reads: the value as JSON, or `<kind>: <message>`, the limit if it was one, and the calls that completed
  (the latest that fit in about #{@max_calls_chars} characters, each cut to #{@max_call_chars}); then what the program
  logged.
  """
  @spec render(t()) :: String.t()
  def render(%Success{} = success), do: success.value_json <> render_logs(success.logs)

  def render(%Failure{} = failure) do
    limit = if failure.limit, do: "\nLimit: #{failure.limit}.", else: ""
    "#{failure.kind}: #{failure.message}#{limit}#{render_calls(failure.calls)}#{render_logs(failure.logs)}"
  end

  defp render_logs([]), do: ""
  defp render_logs(logs), do: "\n\nconsole output:\n" <> Enum.join(logs, "\n")

  defp render_calls([]), do: ""

  defp render_calls(calls) do
    count = length(calls)
    # The latest that fit: the program had got furthest there.
    shown = calls |> Enum.reverse() |> take_fitting(0, [])
    omitted = count - length(shown)

    "\n\n#{count} tool call#{if count > 1, do: "s"} completed before the failure, and their effects took place; " <>
      "reuse their results instead of calling again" <>
      if(omitted > 0, do: " (#{omitted} earlier not shown)", else: "") <>
      ":" <> Enum.map_join(shown, &("\n" <> &1))
  end

  defp take_fitting([], _used, shown), do: shown

  defp take_fitting([call | earlier], used, shown) do
    line = call |> render_call() |> truncate()
    length = String.length(line)
    if used + length > @max_calls_chars, do: shown, else: take_fitting(earlier, used + length + 1, [line | shown])
  end

  defp render_call(%Call{error: nil} = call), do: "tools.#{call.tool}(#{call.args_json}) returned #{call.result_json}"
  defp render_call(%Call{} = call), do: "tools.#{call.tool}(#{call.args_json}) threw: #{call.error}"

  defp truncate(line) do
    if String.length(line) <= @max_call_chars, do: line, else: String.slice(line, 0, @max_call_chars - 1) <> "…"
  end

  @doc """
  The program's value if it has type `type`, fields the type doesn't name being fine: `{:ok, value}`. Otherwise
  `{:error, reason}`: the `Failure`, or a list of how the value doesn't match.
  """
  @spec fetch_value(t(), Type.t()) :: {:ok, term()} | {:error, Failure.t() | [String.t()]}
  def fetch_value(%Failure{} = failure, _type), do: {:error, failure}

  def fetch_value(%Success{value: value}, type) do
    case Type.mismatches(type, value, "value", :ignore) do
      [] -> {:ok, value}
      mismatches -> {:error, mismatches}
    end
  end

  @doc "The result as JSON, as a journal keeps it: the same format as the Kotlin library's."
  @spec to_json(t()) :: String.t()
  def to_json(%Success{} = success),
    do: object([{"type", string("success")}, {"value", success.value_json}, {"logs", strings(success.logs)}])

  def to_json(%Failure{} = failure) do
    object([
      {"type", string("failure")},
      {"kind", string(failure.kind)},
      {"message", string(failure.message)},
      {"limit", failure.limit && string(failure.limit)},
      {"logs", strings(failure.logs)},
      {"calls", if(failure.calls != [], do: "[#{Enum.map_join(failure.calls, ",", &call_json/1)}]")}
    ])
  end

  defp call_json(call) do
    object([
      {"tool", string(call.tool)},
      {"args", Json.json_or_string(call.args_json)},
      {"result", call.result_json && Json.json_or_string(call.result_json)},
      {"error", call.error && string(call.error)}
    ])
  end

  # Values are JSON already, so that a program's value keeps its text; `nil` is a field left out.
  defp object(fields),
    do: "{" <> Enum.map_join(for({_, json} = f when json != nil <- fields, do: f), ",", &field/1) <> "}"

  defp field({name, json}), do: string(name) <> ":" <> json
  defp string(text), do: JSON.encode!(text)
  defp strings([]), do: nil
  defp strings(texts), do: JSON.encode!(texts)

  @doc "The result `to_json/1` gave `json` for. Raises `ArgumentError` if it is no result."
  @spec from_json!(String.t()) :: t()
  def from_json!(json) do
    case Json.decode_ordered!(json) do
      {:object, fields} -> from_fields(Map.new(fields), json)
      _other -> raise ArgumentError, "not a program result: #{json}"
    end
  end

  defp from_fields(%{"type" => "success", "value" => value} = fields, _json),
    do: success(Json.encode_ordered!(value), Map.get(fields, "logs", []))

  defp from_fields(%{"type" => "failure", "kind" => kind, "message" => message} = fields, _json) do
    %Failure{
      kind: kind,
      message: message,
      limit: fields["limit"],
      logs: Map.get(fields, "logs", []),
      calls: fields |> Map.get("calls", []) |> Enum.map(&call_from/1)
    }
  end

  defp from_fields(_fields, json), do: raise(ArgumentError, "not a program result: #{json}")

  defp call_from({:object, fields}) do
    fields = Map.new(fields)
    error = fields["error"]

    %Call{
      tool: fields["tool"],
      args_json: Json.encode_ordered!(fields["args"]),
      result_json: if(error == nil, do: Json.encode_ordered!(fields["result"])),
      error: error
    }
  end
end
