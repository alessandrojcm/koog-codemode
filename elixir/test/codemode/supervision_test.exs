defmodule Codemode.Supervision.LocalTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.SupervisionContract

  alias Codemode.Supervision.{Local, SupervisedAgent}

  @impl true
  def start_supervisor(_agents, max_attempts), do: {Local, start_supervised!({Local, max_attempts: max_attempts})}

  test "attempts have no epoch, and their numbers go on after the supervisor gave up" do
    agent = probe(fn _input, attempt -> if(attempt.number < 3, do: raise("no"), else: "done") end)
    {Local, supervisor} = start_supervisor([agent], 2)
    assert {:error, %SessionFailedError{attempts: 2, cause: %RuntimeError{}}} = Local.run(supervisor, agent, "s", 1)
    assert {:ok, "done"} = Local.run(supervisor, agent, "s", 1)
    assert [%{number: 1, epoch: nil}, %{number: 2}, %{number: 3}] = attempts("s")
  end

  test "a :retry? that raises ends its session and no other" do
    supervisor = start_supervised!({Local, retry?: fn _error -> raise "broken" end})
    agent = %SupervisedAgent{name: "a", run: fn input, _attempt -> if(input, do: "ok", else: raise("no")) end}
    assert {:error, %RuntimeError{message: "broken"}} = Local.run(supervisor, agent, "one", false)
    assert {:ok, "ok"} = Local.run(supervisor, agent, "two", true)
  end

  test "stopping the supervisor stops its attempts" do
    agent = probe(fn _input, _attempt -> Process.sleep(:infinity) end)
    {Local, supervisor} = start_supervisor([agent], 1)
    spawn(fn -> Local.run(supervisor, agent, "s", 1) end)
    assert_receive {:started, _attempt, pid}
    monitor = Process.monitor(pid)
    stop_supervised!(Local)
    assert_receive {:DOWN, ^monitor, _, _, _}
  end
end

defmodule Codemode.Supervision.ClusterTest do
  use ExUnit.Case, async: true
  use Codemode.Testing.SupervisionContract

  import ExUnit.CaptureLog

  alias Codemode.Supervision.Cluster
  alias Codemode.Test.Database

  @moduletag :capture_log

  @impl true
  def start_supervisor(agents, max_attempts) do
    {[conn], prefix} = Database.start()
    {Cluster, start_node(conn, prefix, agents, max_attempts: max_attempts)}
  end

  defp start_node(conn, prefix, agents, opts) do
    opts = Keyword.merge([conn: conn, prefix: prefix, agents: agents, poll_interval: 20, lease: 300], opts)
    start_supervised!({Cluster, opts}, id: make_ref())
  end

  test "an attempt's epoch is its number" do
    agent = probe(fn _input, attempt -> if(attempt.number < 3, do: raise("no"), else: attempt.epoch) end)
    {Cluster, supervisor} = start_supervisor([agent], 3)
    assert {:ok, 3} = Cluster.run(supervisor, agent, "s", 1)
  end

  test "when a node stops renewing its lease, another takes the session, and the old attempt is stopped" do
    {[conn], prefix} = Database.start()
    agent = probe(fn _input, attempt -> if(attempt.number == 1, do: Process.sleep(:infinity), else: "taken") end)
    stuck = start_node(conn, prefix, [agent], [])
    waiting = Task.async(fn -> Cluster.run(stuck, agent, "s", 1) end)
    assert_receive {:started, %{number: 1}, old}, 2_000
    monitor = Process.monitor(old)
    refute_receive {:started, %{number: 2}, _}, 600

    log =
      capture_log(fn ->
        :sys.suspend(stuck)
        start_node(conn, prefix, [agent], [])
        assert {:ok, "taken"} = Task.await(waiting)
        assert Process.alive?(old)
        :sys.resume(stuck)
        assert_receive {:DOWN, ^monitor, _, _, :killed}, 2_000
      end)

    assert log =~ "taken over as attempt 2"
    assert log =~ "has another owner"
  end

  test "a node goes on with a session whose lease another ended, if nobody took it" do
    {[conn], prefix} = Database.start()
    agent = probe(fn input, _attempt -> receive(do: (:go -> input)) end)
    supervisor = start_node(conn, prefix, [agent], [])
    waiting = Task.async(fn -> Cluster.run(supervisor, agent, "s", "x") end)
    assert_receive {:started, %{number: 1}, session}, 2_000
    lease = fn set -> Postgrex.query!(conn, "#{set} WHERE session_id = 's'", []) end
    lease.("UPDATE #{prefix}sessions SET lease_until = NULL")
    assert CodemodeTest.eventually(fn -> lease.("SELECT lease_until FROM #{prefix}sessions").rows != [[nil]] end)
    refute_received {:started, %{number: 2}, _}
    send(session, :go)
    assert {:ok, "x"} = Task.await(waiting)
  end

  test "a session whose node dies on its last attempt fails, and stays failed" do
    {[conn], prefix} = Database.start()
    agent = probe(fn _input, _attempt -> Process.sleep(:infinity) end)
    dying = start_node(conn, prefix, [agent], max_attempts: 1)
    waiting = Task.async(fn -> Cluster.run(dying, agent, "s", 1) end)
    assert_receive {:started, %{number: 1}, _}, 2_000
    :sys.suspend(dying)
    other = start_node(conn, prefix, [agent], max_attempts: 1)
    assert {:error, %SessionFailedError{attempts: 1} = failed} = Task.await(waiting)
    assert Exception.message(failed) =~ "its node died"
    assert {:error, %SessionFailedError{}} = Cluster.run(other, agent, "s", 1)
    refute_receive {:started, %{number: 2}, _}
  end

  test "a node takes no more sessions than :max_sessions, and none of agents it doesn't have" do
    {[conn], prefix} = Database.start()
    agent = probe(fn input, _attempt -> receive(do: (:go -> input)) end)
    supervisor = start_node(conn, prefix, [agent], max_sessions: 1)
    runs = for id <- ["a", "b"], do: Task.async(fn -> Cluster.run(supervisor, agent, id, id) end)
    assert_receive {:started, _, first}, 2_000
    refute_receive {:started, _, _}, 200
    send(first, :go)
    assert_receive {:started, _, second}, 2_000
    send(second, :go)
    assert Task.await_many(runs) == [{:ok, "a"}, {:ok, "b"}]
    assert {:error, :timeout} = Cluster.run(supervisor, %{agent | name: "unknown"}, "c", 1, 100)
  end
end
