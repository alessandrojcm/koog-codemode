defmodule Codemode.Native do
  @moduledoc false
  # The NIF (`native/codemode_nif`). `start/1` returns at once; the run talks to the calling process in messages, listed
  # in the crate's docs.
  use Rustler, otp_app: :codemode, crate: "codemode_nif", mode: :release

  def start(_arg), do: :erlang.nif_error(:nif_not_loaded)
  def reply(_run, _token, _seq, _result), do: :erlang.nif_error(:nif_not_loaded)
  def abort(_run), do: :erlang.nif_error(:nif_not_loaded)
  def active_runs, do: :erlang.nif_error(:nif_not_loaded)
  def snapshot_build, do: :erlang.nif_error(:nif_not_loaded)
end
