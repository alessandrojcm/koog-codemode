defmodule Codemode.SetupError do
  @moduledoc """
  Code mode is wired so that it could not work, or not recover a durable run: running again fails the same way, so the
  supervisors don't retry it.
  """
  defexception [:message]
end

defmodule Codemode.FencedOutError do
  @moduledoc """
  A write carried an epoch that is no longer the run's current one: another owner has claimed the run, or it has
  finished. The caller has lost the run and must stop; nothing it does can reach the journal.
  """
  defexception [:run_id, :epoch, :reason]

  @impl true
  def message(error), do: "Program run #{error.run_id}: epoch #{error.epoch} is fenced out: #{error.reason}"
end

defmodule Codemode.ProgramMismatchError do
  @moduledoc "A replay ran a program other than the one the run's journal was written for."
  defexception [:run_id]

  @impl true
  def message(error) do
    "Program run #{error.run_id} was journaled for another program or tool set; " <>
      "a run id must not be reused for a new program"
  end
end

defmodule Codemode.ReplayDivergedError do
  @moduledoc """
  A replay differed from the run's journal: the program isn't deterministic, or its tools changed. It can't go on.
  """
  defexception [:run_id, :call_index, :detail]

  @impl true
  def message(error),
    do: "Program run #{error.run_id} diverged from its journal at call #{error.call_index}: #{error.detail}"
end

defmodule Codemode.JournalError do
  @moduledoc """
  A journal operation that makes no sense for the run's state: writing to a run never claimed, recording a call twice,
  or deleting a run that hasn't finished.
  """
  defexception [:message]
end

defmodule Codemode.RunCrashedError do
  @moduledoc "The process running a program died, for a reason that is no error of the program's."
  defexception [:reason]

  @impl true
  def message(error), do: "The process running the program died: #{inspect(error.reason)}"
end
