defmodule Codemode.Durable.Recovery do
  @moduledoc """
  Takes over the runs of nodes that are gone: a supervisor only restarts what died on its own node.

  It looks when a node leaves the cluster, and once shortly after starting, for runs left by a cluster that went down
  as a whole. "Gone" only means unreachable from here. A node that is alive on the other side of a network split loses
  its runs too, and learns it when its next journal write is refused.
  """
  use GenServer

  require Logger

  alias Codemode.Durable
  alias Codemode.Durable.Journal

  # Time to connect to the cluster before taking its runs for orphans. Too short is only wasteful, not wrong.
  @settle_ms 2_000

  def start_link(_), do: GenServer.start_link(__MODULE__, nil, name: __MODULE__)

  @doc "Looks for orphans now."
  def sweep, do: GenServer.call(__MODULE__, :sweep)

  @impl true
  def init(nil) do
    :ok = :net_kernel.monitor_nodes(true)
    Process.send_after(self(), :sweep, @settle_ms)
    {:ok, nil}
  end

  @impl true
  def handle_call(:sweep, _from, state), do: {:reply, adopt_orphans(), state}

  @impl true
  def handle_info({:nodedown, node}, state) do
    Logger.info("#{node} is gone")
    adopt_orphans()
    {:noreply, state}
  end

  def handle_info({:nodeup, _node}, state), do: {:noreply, state}

  def handle_info(:sweep, state) do
    adopt_orphans()
    {:noreply, state}
  end

  defp adopt_orphans do
    others = Enum.map(Node.list(), &to_string/1)
    me = to_string(node())

    for [run_id, owner, epoch] <- Journal.unfinished(),
        owner not in others,
        not (owner == me and Durable.whereis(run_id) != nil) do
      :ok = Durable.start_owner(run_id, epoch)
      run_id
    end
  end
end
