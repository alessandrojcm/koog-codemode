if Code.ensure_loaded?(Postgrex) do
  defmodule Codemode.Supervision.Cluster do
    @moduledoc """
    A `Codemode.Supervision` across nodes: sessions are rows in PostgreSQL (`Codemode.Durable.Postgres`), and every node
    runs one of these processes, which takes sessions that nobody holds.

        {Codemode.Supervision.Cluster, name: MyApp.Sessions, conn: MyApp.DB, agents: [agent]}

    The node that runs a session holds a lease on it, which it renews. When the node dies the lease runs out, or, if
    the nodes are connected, ends as soon as another sees it go, and the next node takes the session as its next
    attempt. "Gone" only means out of reach: a node that is alive on the other side of a network split may still run the
    old attempt. An attempt's number is its epoch, so that journals and checkpoints refuse the old one's writes, and
    it is stopped when it fails to renew its lease.

    Options: `:conn`, a `Postgrex` pool; `:agents`, those this node runs; `:max_attempts` (3) in a session's life;
    `:retry?` (`Codemode.Supervision.retryable?/1`); `:lease` (10,000), the longest a dead node's session waits, and
    `:poll_interval` (1,000), how often to look for sessions, both in milliseconds; `:max_sessions` (100) at once on this node;
    `:prefix`; `:name`.

    A session that completed or failed stays that way: `run/5` returns its output or failure without running it. Delete
    its row to run it again. A failure comes back as a `Codemode.Supervision.RemoteError`, which names the
    exception.
    """
    @behaviour Codemode.Supervision

    use GenServer

    require Logger

    alias Codemode.Durable.Postgres
    alias Codemode.Supervision
    alias Codemode.Supervision.{Attempt, AttemptDiedError, RemoteError, SessionFailedError, SupervisedAgent}

    @await_ms 25

    def start_link(opts) do
      {name, opts} = Keyword.split(opts, [:name])

      opts =
        Keyword.validate!(opts, [
          :conn,
          :agents,
          max_attempts: 3,
          retry?: &Supervision.retryable?/1,
          lease: 10_000,
          poll_interval: 1_000,
          max_sessions: 100,
          prefix: Postgres.default_prefix()
        ])

      GenServer.start_link(__MODULE__, Map.new(opts), name)
    end

    @doc """
    Runs session `session_id`, on whichever node takes it, or attaches to it: `{:ok, output}`, `{:error, :timeout}`, or
    `{:error, error}` with a `Codemode.Supervision.SessionFailedError`, or an `ArgumentError` if it is another agent's.
    """
    @impl Supervision
    def run(supervisor, %SupervisedAgent{name: name}, session_id, input, timeout \\ :infinity) do
      %{conn: conn, table: table} = GenServer.call(supervisor, :database)
      deadline = if timeout != :infinity, do: now_ms() + timeout

      sql = "INSERT INTO #{table} (session_id, agent, input) VALUES ($1, $2, $3) ON CONFLICT (session_id) DO NOTHING"
      Postgrex.query!(conn, sql, [session_id, name, JSON.encode!(input)])

      case Postgrex.query!(conn, "SELECT agent FROM #{table} WHERE session_id = $1", [session_id]).rows do
        [[^name]] ->
          GenServer.cast(supervisor, :poll)
          await(conn, table, session_id, deadline)

        [[other]] ->
          {:error, %ArgumentError{message: "session #{session_id} belongs to agent #{other}, not #{name}"}}
      end
    end

    defp await(conn, table, session_id, deadline) do
      sql = "SELECT status, output, failure, attempt FROM #{table} WHERE session_id = $1"

      case Postgrex.query!(conn, sql, [session_id]).rows do
        [["completed", output, _failure, _attempt]] ->
          {:ok, JSON.decode!(output)}

        [["failed", _output, failure, attempt]] ->
          %{"type" => type, "message" => message} = JSON.decode!(failure)
          cause = %RemoteError{type: type, message: message}
          {:error, %SessionFailedError{session_id: session_id, attempts: attempt, cause: cause}}

        [["running" | _rest]] ->
          if deadline && now_ms() >= deadline do
            {:error, :timeout}
          else
            Process.sleep(@await_ms)
            await(conn, table, session_id, deadline)
          end
      end
    end

    defp now_ms, do: System.monotonic_time(:millisecond)

    @impl GenServer
    def init(opts) do
      # Attempts are linked, to end with this process.
      Process.flag(:trap_exit, true)
      _ignored = :net_kernel.monitor_nodes(true)
      agents = Map.new(opts.agents, &{&1.name, &1})
      table = Postgres.validate_prefix!(opts.prefix) <> "sessions"
      :timer.send_interval(opts.poll_interval, :poll)
      :timer.send_interval(max(div(opts.lease, 3), 1), :renew)
      # attempts: monitor => %{session_id, number, pid}
      {:ok, Map.merge(opts, %{agents: agents, table: table, attempts: %{}}), {:continue, :poll}}
    end

    @impl GenServer
    def handle_continue(:poll, state), do: {:noreply, take_sessions(state)}

    @impl GenServer
    def handle_call(:database, _from, state), do: {:reply, Map.take(state, [:conn, :table]), state}

    @impl GenServer
    def handle_cast(:poll, state), do: {:noreply, take_sessions(state)}

    @impl GenServer
    def handle_info(:poll, state), do: {:noreply, take_sessions(state)}
    def handle_info(:renew, state), do: {:noreply, renew(state)}

    def handle_info({:nodedown, node}, state) do
      sql = "UPDATE #{state.table} SET lease_until = NULL WHERE node = $1 AND status = 'running'"
      query(state, sql, [Atom.to_string(node)])
      {:noreply, take_sessions(state)}
    end

    def handle_info({:DOWN, ref, :process, _pid, reason}, %{attempts: attempts} = state)
        when is_map_key(attempts, ref) do
      {attempt, attempts} = Map.pop!(attempts, ref)

      case reason do
        {:attempt, {:ok, json}} -> complete(state, attempt, json)
        {:attempt, {:error, error}} -> failed(state, attempt, error)
        _died -> failed(state, attempt, %AttemptDiedError{reason: reason})
      end

      {:noreply, take_sessions(%{state | attempts: attempts})}
    end

    def handle_info(_nodeup_or_exit, state), do: {:noreply, state}

    # A session whose last attempt's lease ran out has none left: fail it. Otherwise it is ours, for one more attempt.
    # SKIP LOCKED lets nodes that look at once take different ones. One that runs here is not free, even if another node
    # ended its lease on losing sight of this one: `renew/1` finds out whose it is.
    defp take_sessions(state) do
      free =
        "status = 'running' AND (lease_until IS NULL OR lease_until < now()) AND agent = ANY($1) " <>
          "AND session_id <> ALL($2)"

      names = Map.keys(state.agents)
      held = for {_monitor, attempt} <- state.attempts, do: attempt.session_id
      timed_out = %{"type" => inspect(AttemptDiedError), "message" => "its node died, and it had no attempts left"}

      query(
        state,
        "UPDATE #{state.table} SET status = 'failed', failure = $4 WHERE #{free} AND attempt >= $3",
        [names, held, state.max_attempts, JSON.encode!(timed_out)]
      )

      sql = """
      UPDATE #{state.table} SET attempt = attempt + 1, node = $4, lease_until = now() + $5 * interval '1 millisecond'
      WHERE session_id IN (
        SELECT session_id FROM #{state.table} WHERE #{free} AND attempt < $3 LIMIT $6 FOR UPDATE SKIP LOCKED
      )
      RETURNING session_id, agent, input, attempt
      """

      room = state.max_sessions - map_size(state.attempts)
      params = [names, held, state.max_attempts, Atom.to_string(node()), state.lease, max(room, 0)]
      state |> query(sql, params) |> Enum.reduce(state, &start_attempt/2)
    end

    defp start_attempt([session_id, name, input, number], state) do
      if number > 1, do: Logger.info("Session #{session_id} is taken over as attempt #{number}")
      agent = state.agents[name]
      attempt = %Attempt{session_id: session_id, number: number, epoch: number}
      {pid, monitor} = Supervision.spawn_attempt(agent, JSON.decode!(input), attempt)
      held = %{session_id: session_id, number: number, pid: pid}
      put_in(state.attempts[monitor], held)
    end

    defp renew(%{attempts: attempts} = state) when map_size(attempts) == 0, do: state

    defp renew(state) do
      sql = """
      UPDATE #{state.table} AS s SET lease_until = now() + $3 * interval '1 millisecond'
      FROM unnest($1::text[], $2::bigint[]) AS held (session_id, attempt)
      WHERE s.session_id = held.session_id AND s.attempt = held.attempt AND s.status = 'running' AND s.node = $4
      RETURNING s.session_id
      """

      held = Map.values(state.attempts)
      params = [Enum.map(held, & &1.session_id), Enum.map(held, & &1.number), state.lease, Atom.to_string(node())]

      case Postgrex.query(state.conn, sql, params) do
        {:ok, %{rows: rows}} ->
          renewed = MapSet.new(rows, &hd/1)
          Enum.reduce(state.attempts, state, &stop_lost(&1, &2, renewed))

        # If this lasts, the lease runs out and another node takes over; the epochs keep this one's writes out.
        {:error, error} ->
          Logger.warning("Could not renew session leases: #{Exception.message(error)}")
          state
      end
    end

    defp stop_lost({monitor, held}, state, renewed) do
      if MapSet.member?(renewed, held.session_id) do
        state
      else
        Logger.warning("Session #{held.session_id} has another owner; stopping attempt #{held.number}")
        Process.demonitor(monitor, [:flush])
        Process.exit(held.pid, :kill)
        %{state | attempts: Map.delete(state.attempts, monitor)}
      end
    end

    defp complete(state, attempt, json),
      do: finish(state, attempt, "status = 'completed', output = $3", json)

    defp failed(state, attempt, error) do
      failure = JSON.encode!(describe(error))

      if attempt.number < state.max_attempts and retry?(state, error),
        do: finish(state, attempt, "lease_until = NULL, failure = $3", failure),
        else: finish(state, attempt, "status = 'failed', failure = $3", failure)
    end

    defp retry?(state, error) do
      state.retry?.(error)
    rescue
      broken ->
        Logger.error("The :retry? function failed: #{Exception.message(broken)}")
        false
    end

    # The exception that decides whether to retry is the innermost: name that one.
    defp describe(%{cause: %_type{} = cause}) when is_exception(cause), do: describe(cause)
    defp describe(%type{} = error), do: %{"type" => inspect(type), "message" => Exception.message(error)}

    # Only as long as the session is still this attempt's.
    defp finish(state, attempt, set, value) do
      sql = "UPDATE #{state.table} SET #{set} WHERE session_id = $1 AND attempt = $2 AND status = 'running'"
      query(state, sql, [attempt.session_id, attempt.number, value])
    end

    # The database being away must not take the node's sessions down: what isn't written now, a lease running out makes up
    # for.
    defp query(state, sql, params) do
      case Postgrex.query(state.conn, sql, params) do
        {:ok, %{rows: rows}} ->
          rows || []

        {:error, error} ->
          Logger.warning("Supervising sessions: #{Exception.message(error)}")
          []
      end
    end
  end
end
