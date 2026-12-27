defmodule Codemode.Supervision do
  @moduledoc """
  Runs agent sessions to completion across crashes: when an attempt fails, or the node running it dies, the session is
  run again with a higher attempt number. The new attempt resumes from what the session keeps: its checkpoint
  (`Codemode.Session`) and its programs' journals (`Codemode.Durable`).

  `Codemode.Supervision.Local` retries on this node, `Codemode.Supervision.Cluster` on any node that shares a PostgreSQL
  database. Both keep to this contract:

  - A session's attempt numbers only increase, and at most one attempt is current.
  - Running a session that is running or has completed attaches to it: it gives the same output, and never a second copy.
  - A caller that dies or times out leaves the session running.
  """

  defmodule Attempt do
    @moduledoc """
    The attempt a session's function runs as; pass it on to `Codemode.run/3` or `Codemode.Session.run/3`. `:epoch` is what
    its durable runs claim their journals with: the attempt's number if two attempts could overlap, on different nodes,
    so that the later fences out the earlier; `nil`, for the journal's next, if they can't.
    """
    @enforce_keys [:session_id, :number]
    defstruct [:session_id, :number, :epoch]
    @type t :: %__MODULE__{session_id: String.t(), number: pos_integer(), epoch: pos_integer() | nil}
  end

  defmodule SupervisedAgent do
    @moduledoc """
    What a supervisor runs a session with. Input and output are JSON on the way, so both arrive decoded: with string keys.
    Every node that may run its sessions needs an agent of the same name.
    """
    @enforce_keys [:name, :run]
    defstruct [:name, :run]
    @type t :: %__MODULE__{name: String.t(), run: (input :: term(), Codemode.Supervision.Attempt.t() -> term())}
  end

  defmodule SessionFailedError do
    @moduledoc "The supervisor gave up on a session; `:cause` is its last attempt's failure."
    defexception [:session_id, :attempts, :cause]

    @impl true
    def message(error) do
      "Supervised session #{error.session_id} failed after #{error.attempts} attempts: #{Exception.message(error.cause)}"
    end
  end

  defmodule AttemptDiedError do
    @moduledoc "An attempt's process died without an exception of its own."
    defexception [:reason]

    @impl true
    def message(error), do: "the attempt's process died: #{inspect(error.reason)}"
  end

  defmodule RemoteError do
    @moduledoc "An attempt's failure as `Codemode.Supervision.Cluster` keeps it: the exception's module name and message."
    defexception [:type, :message]
  end

  @doc "Runs `agent` on `input` as session `session_id` and waits for its output."
  @callback run(supervisor :: term(), SupervisedAgent.t(), session_id :: String.t(), input :: term(), timeout()) ::
              {:ok, term()} | {:error, Exception.t()} | {:error, :timeout}

  @terminal [
    Codemode.FencedOutError,
    Codemode.ProgramMismatchError,
    Codemode.ReplayDivergedError,
    Codemode.SetupError
  ]

  @doc """
  Whether a failed attempt is worth another: not if `error`, or a `:cause` in it, is a fenced-out, mismatched or diverged
  run, or a wrong setup, which would fail the same way again.
  """
  @spec retryable?(term()) :: boolean()
  def retryable?(%type{} = error), do: type not in @terminal and retryable?(Map.get(error, :cause))
  def retryable?(_none), do: true

  @doc false
  # Runs an attempt in a linked process, which exits with `{:attempt, {:ok, output as JSON} | {:error, exception}}`.
  # Monitored from its first moment: a quick one could be gone before a separate monitor, and its output lost.
  def spawn_attempt(agent, input, attempt),
    do: Process.spawn(fn -> exit({:attempt, attempt(agent, input, attempt)}) end, [:link, :monitor])

  defp attempt(agent, input, attempt) do
    {:ok, JSON.encode!(agent.run.(input, attempt))}
  rescue
    error -> {:error, error}
  catch
    kind, reason -> {:error, %AttemptDiedError{reason: {kind, reason}}}
  end
end
