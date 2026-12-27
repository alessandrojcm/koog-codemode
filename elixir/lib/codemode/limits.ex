defmodule Codemode.Limits do
  @moduledoc """
  What bounds a program. Every limit is optional: `nil` is no limit. A program that goes over one fails with the
  limit's error kind, and the LLM reads the limit's name and value after the error.

  - `:timeout` (`TimeoutExceeded`), in milliseconds: the longest a program may run, 10 seconds by default. On the default
    `:wall` clock **time spent waiting for tools counts**.
  - `:clock`: `:wall`, or `:thread_cpu`, which counts the CPU time the program uses; waits then count only up to ten
    times the limit.
  - `:slice` (`SliceExceeded`), in milliseconds: the longest a program may compute without awaiting a tool. It stops
    `while (true) {}` quickly, however slow the tools are.
  - `:max_steps` (`StepExceeded`): the most interpreter steps, a bound that doesn't depend on the machine.
  - `:max_heap_bytes` (`MemoryLimitExceeded`): the most bytes the program's heap may hold.
  - `:max_tool_calls` (`ToolCallLimitExceeded`): the most tool calls a program may make. One past it throws without
    running.
  - `:max_concurrent_tool_calls`: the most tool calls that run at once; further ones wait.

  Limits aren't part of a durable run's program hash. `:max_tool_calls` counts replayed calls too.
  """
  defstruct timeout: 10_000,
            clock: :wall,
            slice: nil,
            max_steps: nil,
            max_heap_bytes: nil,
            max_tool_calls: nil,
            max_concurrent_tool_calls: nil

  @type t :: %__MODULE__{
          timeout: pos_integer() | nil,
          clock: :wall | :thread_cpu,
          slice: pos_integer() | nil,
          max_steps: pos_integer() | nil,
          max_heap_bytes: pos_integer() | nil,
          max_tool_calls: non_neg_integer() | nil,
          max_concurrent_tool_calls: pos_integer() | nil
        }

  @doc "The limits `opts` give. Raises `ArgumentError` for an unknown one, or a value that can't be a limit."
  @spec new(t() | keyword()) :: t()
  def new(%__MODULE__{} = limits), do: limits |> Map.from_struct() |> Enum.to_list() |> new()

  def new(opts) do
    limits = struct!(__MODULE__, opts)
    if limits.clock not in [:wall, :thread_cpu], do: raise(ArgumentError, "no such clock: #{inspect(limits.clock)}")

    for {name, value} <- Map.from_struct(limits), name != :clock and value != nil do
      least = if name == :max_tool_calls, do: 0, else: 1

      if not (is_integer(value) and value >= least),
        do: raise(ArgumentError, "#{name} must be an integer of at least #{least}, was #{inspect(value)}")
    end

    limits
  end

  @doc "What the limit behind error `kind` is set to, for the LLM to read after the error; `nil` if none."
  @spec describe(t(), String.t()) :: String.t() | nil
  def describe(%__MODULE__{timeout: ms} = limits, "TimeoutExceeded") when ms != nil,
    do: "timeout = #{duration(ms)}, #{counts(limits.clock)}"

  def describe(%__MODULE__{slice: ms} = limits, "SliceExceeded") when ms != nil,
    do: "slice = #{duration(ms)} of computing between two tool results, #{counts(limits.clock)}"

  def describe(%__MODULE__{max_steps: steps}, "StepExceeded") when steps != nil, do: "max_steps = #{steps}"

  def describe(%__MODULE__{max_heap_bytes: bytes}, "MemoryLimitExceeded") when bytes != nil,
    do: "max_heap_bytes = #{bytes}"

  def describe(%__MODULE__{max_tool_calls: calls}, "ToolCallLimitExceeded") when calls != nil,
    do: "max_tool_calls = #{calls} per program"

  def describe(%__MODULE__{}, _kind), do: nil

  defp counts(:wall), do: "wall-clock time with tool waits included"
  defp counts(:thread_cpu), do: "CPU time, with tool waits allowed up to ten times the limit"

  defp duration(ms) when rem(ms, 1000) == 0, do: "#{div(ms, 1000)}s"
  defp duration(ms), do: "#{ms}ms"

  @doc false
  def native(%__MODULE__{} = limits) do
    %{
      timeout_ms: limits.timeout,
      clock: limits.clock,
      slice_ms: limits.slice,
      max_steps: limits.max_steps,
      max_heap_bytes: limits.max_heap_bytes,
      max_tool_calls: limits.max_tool_calls
    }
  end
end
