defmodule Codemode.RedisExampleJournalStoreTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.JournalStoreContract

  alias Codemode.Examples.RedisJournalStore
  alias Codemode.JournalError
  alias Codemode.Test.Redis

  @impl true
  def new_stores(_context) do
    {[one, other], prefix} = Redis.start(2)

    {RedisJournalStore.new(one, prefix: prefix),
     RedisJournalStore.new(other, prefix: prefix, durability: {:fsynced, 0})}
  end

  test "a write that too few replicas have is an error", %{store: store} do
    store = %{store | durability: {:replicated, 1}, wait_timeout: 50}
    assert {:error, %JournalError{message: "Redis wrote it" <> _rest}} = JournalStore.claim(store, header())
    # It stands all the same.
    assert {:ok, %{epoch: 1}} = JournalStore.read(store, "run-1")
  end

  test "an epoch above 2^53 stays exact", %{store: store} do
    assert {:ok, %{epoch: 9_007_199_254_740_993}} = JournalStore.claim(store, header(), 9_007_199_254_740_993)
    assert {:ok, %{epoch: 9_007_199_254_740_994}} = JournalStore.claim(store, header())
  end

  test "scripts flushed from the server are sent again", %{store: store} do
    epoch = epoch(store)
    Redix.command!(store.conn, ["SCRIPT", "FLUSH"])
    assert :ok = JournalStore.record_call(store, "run-1", epoch, call(0))
  end

  test "a Redis that can't be reached is an error, not a crash" do
    store = RedisJournalStore.new(start_supervised!({Redix, host: "127.0.0.1", port: 1}))
    assert {:error, %Redix.ConnectionError{}} = JournalStore.read(store, "run-1")
    assert {:error, %Redix.ConnectionError{}} = JournalStore.claim(store, header())
  end
end

defmodule Codemode.RedisExampleSnapshotStoreTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.SnapshotStoreContract

  alias Codemode.Examples.RedisSnapshotStore
  alias Codemode.Test.Redis

  @impl true
  def new_store(_context) do
    {[conn], prefix} = Redis.start(1)
    RedisSnapshotStore.new(conn, prefix: prefix)
  end
end
