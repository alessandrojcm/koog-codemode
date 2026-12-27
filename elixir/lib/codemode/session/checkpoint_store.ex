defmodule Codemode.Session.CheckpointStore do
  @moduledoc """
  Where a durable `Codemode.Session` keeps its sessions' messages: `Codemode.Session.InMemoryCheckpointStore`,
  `Codemode.Session.PostgresCheckpointStore`, or your own. A store is a struct whose module has this behaviour.

  An attempt claims the session with its epoch before it reads it. From then on an attempt with a lower epoch, which may
  still run on a node taken for dead, gets a `Codemode.FencedOutError` from both functions. Equal epochs share the
  session: attempts that never overlap all have epoch 0.
  """
  @type t :: struct()

  @doc "Raises the session's epoch to `epoch` and returns its messages, or `nil` if it has none."
  @callback claim(t(), session_id :: String.t(), epoch :: non_neg_integer()) ::
              {:ok, [map()] | nil} | {:error, Exception.t()}

  @doc "Replaces the session's messages, if `epoch` is still its epoch. Returns once that is durable."
  @callback save(t(), session_id :: String.t(), epoch :: non_neg_integer(), messages :: [map()]) ::
              :ok | {:error, Exception.t()}

  @doc "Forgets the session."
  @callback delete(t(), session_id :: String.t()) :: :ok | {:error, Exception.t()}

  @doc false
  def claim(%store{} = s, session_id, epoch), do: store.claim(s, session_id, epoch)
  @doc false
  def save(%store{} = s, session_id, epoch, messages), do: store.save(s, session_id, epoch, messages)
  @doc false
  def delete(%store{} = s, session_id), do: store.delete(s, session_id)

  @doc false
  def fenced(session_id, epoch) do
    {:error,
     %Codemode.FencedOutError{run_id: session_id, epoch: epoch, reason: "a later attempt has the session's checkpoint"}}
  end
end
