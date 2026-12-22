defmodule Codemode.Application do
  @moduledoc false
  use Application

  @impl true
  def start(_type, _args) do
    children = if Application.fetch_env!(:codemode, :durable), do: durable(), else: []
    Supervisor.start_link(children, strategy: :rest_for_one, name: Codemode.Supervisor)
  end

  defp durable do
    [
      {Postgrex, [name: Codemode.Durable.DB] ++ Application.fetch_env!(:codemode, :postgres)},
      Codemode.Durable.Schema,
      {Registry, keys: :unique, name: Codemode.Durable.Registry},
      # Restarting a run is routine here, so one that keeps crashing must not soon take every other run down with the
      # supervisor.
      {DynamicSupervisor, name: Codemode.Durable.RunSupervisor, max_restarts: 100, max_seconds: 5},
      Codemode.Durable.Recovery
    ]
  end
end
