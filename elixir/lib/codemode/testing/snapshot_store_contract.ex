defmodule Codemode.Testing.SnapshotStoreContract do
  @moduledoc """
  The `Codemode.Durable.SnapshotStore` contract as tests. Use it in your store's tests, as
  `Codemode.Testing.JournalStoreContract`, and define `new_store/1`, which returns one that holds no snapshots.
  """
  alias Codemode.Durable.SnapshotStore
  alias Codemode.Durable.SnapshotStore.Snapshot

  @doc "A store holding no snapshots."
  @callback new_store(map()) :: SnapshotStore.t()

  @doc false
  def snapshot(delivered, overrides \\ []) do
    struct!(%Snapshot{run_id: "run-1", build: "a", delivered: delivered, bytes: "state #{delivered}"}, overrides)
  end

  defmacro __using__(_opts) do
    quote location: :keep do
      @behaviour Codemode.Testing.SnapshotStoreContract

      import Codemode.Testing.SnapshotStoreContract, only: [snapshot: 1, snapshot: 2]

      alias Codemode.Durable.SnapshotStore

      setup context, do: %{store: new_store(context)}

      describe "snapshot store contract" do
        test "a snapshot reads back as it was put, and a run without one has none", %{store: store} do
          assert {:ok, nil} = SnapshotStore.latest(store, "run-1", "a")
          snapshot = snapshot(4, bytes: :binary.copy(for(byte <- 0..255, into: <<>>, do: <<byte>>), 1200))
          assert :ok = SnapshotStore.put(store, snapshot)
          assert {:ok, ^snapshot} = SnapshotStore.latest(store, "run-1", "a")
        end

        test "the one with the most results is kept, and the first of equals", %{store: store} do
          for delivered <- [4, 12, 8], do: :ok = SnapshotStore.put(store, snapshot(delivered))
          :ok = SnapshotStore.put(store, snapshot(12, bytes: "another state"))
          assert {:ok, snapshot(12)} == SnapshotStore.latest(store, "run-1", "a")
        end

        test "racing puts leave the one with the most results", %{store: store} do
          1..32 |> Enum.shuffle() |> Task.async_stream(&SnapshotStore.put(store, snapshot(&1))) |> Stream.run()
          assert {:ok, snapshot(32)} == SnapshotStore.latest(store, "run-1", "a")
        end

        test "they are kept per run and build, and deleted for every build", %{store: store} do
          all = [snapshot(4), snapshot(9, build: "b"), snapshot(6, run_id: "other")]
          for snapshot <- all, do: :ok = SnapshotStore.put(store, snapshot)

          for snapshot <- all,
              do: assert({:ok, snapshot} == SnapshotStore.latest(store, snapshot.run_id, snapshot.build))

          assert :ok = SnapshotStore.delete(store, "run-1")
          assert :ok = SnapshotStore.delete(store, "missing")
          assert {:ok, nil} = SnapshotStore.latest(store, "run-1", "a")
          assert {:ok, nil} = SnapshotStore.latest(store, "run-1", "b")
          assert {:ok, %{delivered: 6}} = SnapshotStore.latest(store, "other", "a")
          assert :ok = SnapshotStore.put(store, snapshot(2))
          assert {:ok, snapshot(2)} == SnapshotStore.latest(store, "run-1", "a")
        end
      end
    end
  end
end
