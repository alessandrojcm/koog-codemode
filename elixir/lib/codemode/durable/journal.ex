defmodule Codemode.Durable.Journal do
  @moduledoc """
  A program run's journal, as a `Codemode.Durable.JournalStore` holds it: its header, the epoch of the owner that
  claimed it last, its recorded calls in delivery order, and the run's result as JSON once it has finished.
  """

  defmodule Header do
    @moduledoc """
    What a journal is about, written by the first claim and never changed. A replay reinstalls `:random_seed` and
    `:started_at_ms` (milliseconds since the Unix epoch), so `Math.random`, `crypto` and `Date.now` give the program
    the same values again.
    """
    @enforce_keys [:run_id, :program_hash, :random_seed, :started_at_ms]
    defstruct [:run_id, :program_hash, :random_seed, :started_at_ms, :code_mode_tool]

    @type t :: %__MODULE__{
            run_id: String.t(),
            program_hash: String.t(),
            random_seed: integer(),
            started_at_ms: integer(),
            code_mode_tool: String.t() | nil
          }

    @doc """
    Which of the journals a run id has had this is: its random seed in hex. A run deleted and run again gets a new one,
    so its call keys differ from the deleted run's.
    """
    @spec generation(t()) :: String.t()
    def generation(%__MODULE__{random_seed: seed}), do: Base.encode16(<<seed::64>>, case: :lower)
  end

  defmodule RecordedCall do
    @moduledoc """
    A tool call and what the program received. `:call_index` is its place in program order and `:delivery_index` its
    result's place in delivery order, both from 0.
    """
    @enforce_keys [:call_index, :delivery_index, :tool, :args_json, :result]
    defstruct [:call_index, :delivery_index, :tool, :args_json, :result]

    @type t :: %__MODULE__{
            call_index: non_neg_integer(),
            delivery_index: non_neg_integer(),
            tool: String.t(),
            args_json: String.t(),
            result: {:ok, json :: String.t()} | {:error, message :: String.t()}
          }
  end

  @enforce_keys [:header, :epoch]
  defstruct [:header, :epoch, :result_json, calls: []]

  @type t :: %__MODULE__{
          header: Header.t(),
          epoch: pos_integer(),
          calls: [RecordedCall.t()],
          result_json: String.t() | nil
        }
end
