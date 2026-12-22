defmodule Codemode.Native do
  @moduledoc """
  The NIF (`native/codemode_nif`). `start/1` returns at once; the run talks to the calling process in messages, listed
  in the crate's docs.
  """
  use Rustler, otp_app: :codemode, crate: "codemode_nif", mode: :release

  def start(_arg), do: :erlang.nif_error(:nif_not_loaded)
  def reply(_run, _token, _seq, _result), do: :erlang.nif_error(:nif_not_loaded)
  def abort(_run), do: :erlang.nif_error(:nif_not_loaded)
  def active_runs, do: :erlang.nif_error(:nif_not_loaded)
  def snapshot_build, do: :erlang.nif_error(:nif_not_loaded)

  @default_limits %{
    timeout_ms: nil,
    clock: :wall,
    # A NIF shares the node with everything else on it, so compute and memory are bounded unless told otherwise.
    slice_ms: 5_000,
    max_steps: nil,
    max_heap_bytes: 64 * 1024 * 1024,
    max_tool_calls: nil
  }

  @doc "The limits a run gets, with `overrides` (a keyword list) applied."
  def limits(overrides), do: Map.merge(@default_limits, Map.new(overrides))
end
