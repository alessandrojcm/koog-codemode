defmodule Codemode.ProgramCall do
  @moduledoc """
  Where a tool call comes from, as a tool whose `:run` takes two arguments gets it.

  - `:call_key` is `<run id>:<generation>:<call index>`. In a durable run a call that was in flight when the run died is
    made again with the same key, so a tool with side effects dedupes on it, with a
    `Codemode.Durable.IdempotencyStore` for example. It must then return the first call's result, not only skip the
    effect. Without durable code mode no key ever repeats.
  - `:run_id` is the program run's id.
  - `:call_index` is the call's place in program order, from 0.
  - `:code_mode_tool` and `:code_mode_call_id` name the code-mode call whose program made it; the id is `nil` if
    `Codemode.run/3` wasn't given one.

  A tool the LLM calls directly, through `Codemode.Session`, gets one too, with `:code_mode_tool` and `:call_index` `nil`
  and the tool call's run id as its key.
  """
  @enforce_keys [:run_id, :call_key]
  defstruct [:run_id, :call_key, :call_index, :code_mode_tool, :code_mode_call_id]

  @type t :: %__MODULE__{
          run_id: String.t(),
          call_key: String.t(),
          call_index: non_neg_integer() | nil,
          code_mode_tool: String.t() | nil,
          code_mode_call_id: String.t() | nil
        }
end
