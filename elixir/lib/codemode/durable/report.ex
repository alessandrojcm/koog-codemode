defmodule Codemode.Durable.Report do
  @moduledoc """
  What one execution of a durable run did, in the metadata of the telemetry event `[:codemode, :durable, :stop]`.
  Replayed calls emit no tool events, because they don't run; this is how a recovered run shows up.

  - `:epoch` is `nil` if it stopped before claiming the run.
  - `:resumed_from_snapshot`: how many results the snapshot it resumed from had delivered, if it did.
  - `:replayed_calls` were answered by the journal, `:live_calls` ran and were journaled, and `:unjournaled_calls` started
    to run without their result reaching the journal: their effects may have taken place.
  - `:returned_recorded_result`: the run had finished before, and the program didn't run.
  - `:failure`: the exception that stopped it, other than the program's own failure.
  """
  @enforce_keys [:run_id]
  defstruct [
    :run_id,
    :epoch,
    :resumed_from_snapshot,
    :failure,
    replayed_calls: 0,
    live_calls: 0,
    unjournaled_calls: 0,
    returned_recorded_result: false
  ]

  @type t :: %__MODULE__{
          run_id: String.t(),
          epoch: pos_integer() | nil,
          resumed_from_snapshot: pos_integer() | nil,
          replayed_calls: non_neg_integer(),
          live_calls: non_neg_integer(),
          unjournaled_calls: non_neg_integer(),
          returned_recorded_result: boolean(),
          failure: Exception.t() | nil
        }

  @doc "Whether the execution continued a run an earlier one had started."
  @spec recovered?(t()) :: boolean()
  def recovered?(report),
    do: report.resumed_from_snapshot != nil or report.replayed_calls > 0 or report.returned_recorded_result
end
