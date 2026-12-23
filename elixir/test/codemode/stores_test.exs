defmodule Codemode.InMemoryJournalStoreTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.JournalStoreContract

  alias Codemode.Durable.InMemoryJournalStore

  @impl true
  def new_stores(_context) do
    store = InMemoryJournalStore.new(start_supervised!(InMemoryJournalStore))
    {store, store}
  end
end

defmodule Codemode.InMemorySnapshotStoreTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.SnapshotStoreContract

  alias Codemode.Durable.InMemorySnapshotStore

  @impl true
  def new_store(_context), do: InMemorySnapshotStore.new(start_supervised!(InMemorySnapshotStore))
end

defmodule Codemode.PostgresJournalStoreTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.JournalStoreContract

  alias Codemode.Durable.{Postgres, PostgresJournalStore}
  alias Codemode.Test.Database

  @impl true
  def new_stores(_context) do
    {[one, other], prefix} = Database.start(2)
    {PostgresJournalStore.new(one, prefix: prefix), PostgresJournalStore.new(other, prefix: prefix)}
  end

  test "a statement that times out behind another's lock writes nothing", %{store: store, other: other} do
    epoch = epoch(store)

    Postgrex.transaction(other.conn, fn conn ->
      Postgrex.query!(conn, "SELECT 1 FROM #{store.prefix}runs FOR UPDATE", [])

      Postgrex.transaction(store.conn, fn conn ->
        Postgrex.query!(conn, "SET LOCAL statement_timeout = 50", [])
        blocked = %{store | conn: conn}
        assert {:error, %Postgrex.Error{}} = JournalStore.record_call(blocked, "run-1", epoch, call(0))
      end)
    end)

    assert {:ok, %{calls: []}} = JournalStore.read(store, "run-1")
    assert :ok = JournalStore.record_call(store, "run-1", epoch, call(0))
  end

  test "a database that can't be reached is an error, not a crash" do
    options = Keyword.merge(Database.options(), port: 1, queue_target: 50, queue_interval: 50, pool_size: 1)

    ExUnit.CaptureLog.capture_log(fn ->
      store = PostgresJournalStore.new(start_supervised!({Postgrex, options}))
      assert {:error, %DBConnection.ConnectionError{}} = JournalStore.read(store, "run-1")
      assert {:error, %DBConnection.ConnectionError{}} = JournalStore.claim(store, header())
      assert {:error, %DBConnection.ConnectionError{}} = JournalStore.record_call(store, "run-1", 1, call(0))
    end)
  end

  test "creating the tables is idempotent, also from several nodes at once", %{store: store} do
    1..8
    |> Task.async_stream(fn _ -> Postgres.create!(store.conn, store.prefix) end)
    |> Enum.each(&assert(&1 == {:ok, :ok}))
  end

  test "a prefix that isn't a plain identifier is rejected" do
    for prefix <- ["a b", "a;", "1a", "a.b.c", "\"a\"", "a-", String.duplicate("a", 53), "a\n"],
        do: assert_raise(ArgumentError, fn -> Postgres.ddl(prefix) end)

    for prefix <- ["", "app.", "app.codemode_", "Codemode_1"], do: assert([_ | _] = Postgres.ddl(prefix))
  end

  test "stored results read back as text in SQL", %{store: store} do
    :ok = JournalStore.complete(store, "run-1", epoch(store), ~s({"type":"success","value":36}))
    sql = "SELECT output::json #>> '{}' FROM #{store.prefix}runs"
    assert %{rows: [[~s({"type":"success","value":36})]]} = Postgrex.query!(store.conn, sql, [])
  end
end

defmodule Codemode.PostgresSnapshotStoreTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.SnapshotStoreContract

  alias Codemode.Durable.PostgresSnapshotStore
  alias Codemode.Test.Database

  @impl true
  def new_store(_context) do
    {[conn], prefix} = Database.start()
    PostgresSnapshotStore.new(conn, prefix: prefix)
  end
end

defmodule Codemode.CheckpointStoresTest do
  use ExUnit.Case, async: true

  alias Codemode.Agent.{CheckpointStore, InMemoryCheckpointStore, PostgresCheckpointStore}
  alias Codemode.FencedOutError
  alias Codemode.Test.Database

  for kind <- [:in_memory, :postgres] do
    test "a later attempt fences out an earlier one: #{kind}" do
      store = new_store(unquote(kind))
      messages = [%{"role" => "user", "content" => "hi \0"}]
      assert {:error, %FencedOutError{}} = CheckpointStore.save(store, "s", 1, messages)
      assert {:ok, nil} = CheckpointStore.claim(store, "s", 1)
      assert :ok = CheckpointStore.save(store, "s", 1, messages)
      assert {:ok, ^messages} = CheckpointStore.claim(store, "s", 1)
      assert {:ok, ^messages} = CheckpointStore.claim(store, "s", 2)
      assert {:error, %FencedOutError{}} = CheckpointStore.save(store, "s", 1, [])
      assert {:error, %FencedOutError{}} = CheckpointStore.claim(store, "s", 1)
      assert {:ok, ^messages} = CheckpointStore.claim(store, "s", 2)
      assert :ok = store.__struct__.delete(store, "s")
      assert {:ok, nil} = CheckpointStore.claim(store, "s", 1)
    end
  end

  defp new_store(:in_memory), do: InMemoryCheckpointStore.new(start_supervised!(InMemoryCheckpointStore))

  defp new_store(:postgres) do
    {[conn], prefix} = Database.start()
    PostgresCheckpointStore.new(conn, prefix: prefix)
  end
end
