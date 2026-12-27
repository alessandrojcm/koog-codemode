defmodule Codemode.Durable do
  @moduledoc """
  Makes program runs durable: a run that died with its process or node resumes instead of repeating its tool calls.

      durable = Codemode.Durable.new(
        journal: Codemode.Durable.PostgresJournalStore.new(MyApp.DB),
        snapshots: Codemode.Durable.PostgresSnapshotStore.new(MyApp.DB)
      )

      Codemode.run(code_mode, program, durable: durable, session_id: "order-42", call_id: tool_call_id)

  Each tool result is appended to the run's journal before the program receives it. Running the same program under the
  same session and call id again replays the journal: journaled calls get their recorded results, in the recorded order,
  without the tools running; the first call with no record, and every one after it, runs. A finished run returns its
  recorded result. `Math.random`, `crypto` and `Date.now` give the same values again, and `Date.now` doesn't advance.

  A call in flight when a run died is made again with the same call key (`Codemode.ProgramCall`), so a tool with side
  effects must dedupe on it: see `Codemode.Durable.IdempotencyStore`.

  With `:snapshots`, a recovery resumes from the latest snapshot, taken about every `:snapshot_every` results, and
  replays only the results after it. Snapshots only save time; a missing or unusable one means a full replay.

  What makes a run unsafe to continue is an `{:error, exception}` of `Codemode.run/3`, not a result for the LLM:
  `Codemode.FencedOutError`, `Codemode.ProgramMismatchError`, `Codemode.ReplayDivergedError`, `Codemode.SetupError` and
  the journal store's own errors.

  Something has to notice the death and run the session again: `Codemode.Supervision`. `Codemode.Durable.Runs` lists,
  abandons and deletes runs.
  """
  alias Codemode.Durable.{JournalStore, SnapshotStore}

  @enforce_keys [:journal]
  defstruct [:journal, :snapshots, snapshot_every: 32]

  @type t :: %__MODULE__{
          journal: JournalStore.t(),
          snapshots: SnapshotStore.t() | nil,
          snapshot_every: pos_integer()
        }

  @doc "Options: `:journal`, which is required, `:snapshots` and `:snapshot_every`."
  @spec new(keyword()) :: t()
  def new(opts) do
    durable = struct!(__MODULE__, opts)

    if not (is_integer(durable.snapshot_every) and durable.snapshot_every > 0),
      do: raise(ArgumentError, "snapshot_every must be positive, was #{inspect(durable.snapshot_every)}")

    durable
  end
end
