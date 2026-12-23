defmodule Codemode.Supervision.Local do
  @moduledoc """
  A `Codemode.Supervision` on this node: a process that runs each session's attempts one after another, each in a process
  of its own, whose death is a failed attempt like any other.

      {Codemode.Supervision.Local, name: MyApp.Sessions, max_attempts: 3}

  Options: `:max_attempts` (3) per call that starts a session, `:retry?` (`Codemode.Supervision.retryable?/1`), and
  `:name`.

  A completed session's output stays in memory. One it gave up on is forgotten but for its attempt numbers: a later
  `run/5` starts it again, and its programs resume from their journals. Attempts have no epoch, since they never overlap,
  so another supervisor, in a later life of the node, can resume a session from a shared journal.
  """
  @behaviour Codemode.Supervision

  use GenServer

  alias Codemode.Supervision
  alias Codemode.Supervision.{Attempt, AttemptDiedError, SessionFailedError, SupervisedAgent}

  def start_link(opts \\ []) do
    {name, opts} = Keyword.split(opts, [:name])
    opts = Keyword.validate!(opts, max_attempts: 3, retry?: &Supervision.retryable?/1)
    if opts[:max_attempts] < 1, do: raise(ArgumentError, "max_attempts must be at least 1")
    GenServer.start_link(__MODULE__, Map.new(opts), name)
  end

  @doc """
  Runs session `session_id`, or attaches to it: `{:ok, output}`, or `{:error, error}` with a
  `Codemode.Supervision.SessionFailedError`, or an `ArgumentError` if the session is another agent's.
  """
  @impl Supervision
  def run(supervisor, %SupervisedAgent{} = agent, session_id, input, timeout \\ :infinity) do
    case GenServer.call(supervisor, {:run, agent, session_id, input}, timeout) do
      {:ok, json} -> {:ok, JSON.decode!(json)}
      {:error, error} -> {:error, error}
    end
  catch
    :exit, {:timeout, _call} -> {:error, :timeout}
  end

  @impl GenServer
  def init(opts) do
    # Attempts are linked, to end with this process.
    Process.flag(:trap_exit, true)
    # sessions: id => %{agent, input, tries, output, waiting}; attempts: monitor => session id
    {:ok, Map.merge(opts, %{sessions: %{}, attempts: %{}, numbers: %{}})}
  end

  @impl GenServer
  def handle_call({:run, agent, session_id, input}, from, state) do
    case state.sessions do
      %{^session_id => %{agent: %{name: name}}} when name != agent.name ->
        message = "session #{session_id} belongs to agent #{name}, not #{agent.name}"
        {:reply, {:error, %ArgumentError{message: message}}, state}

      %{^session_id => %{output: json}} when json != nil ->
        {:reply, {:ok, json}, state}

      %{^session_id => _running} ->
        {:noreply, update_in(state.sessions[session_id].waiting, &[from | &1])}

      _new ->
        # Through JSON, as a supervisor that moves sessions between nodes does.
        input = input |> JSON.encode!() |> JSON.decode!()
        session = %{agent: agent, input: input, tries: 0, output: nil, waiting: [from]}
        {:noreply, start_attempt(put_in(state.sessions[session_id], session), session_id)}
    end
  end

  @impl GenServer
  def handle_info({:DOWN, ref, :process, _pid, reason}, %{attempts: attempts} = state) when is_map_key(attempts, ref) do
    {session_id, attempts} = Map.pop!(attempts, ref)
    state = %{state | attempts: attempts}

    case reason do
      {:attempt, {:ok, json}} -> {:noreply, complete(state, session_id, json)}
      {:attempt, {:error, error}} -> {:noreply, failed(state, session_id, error)}
      _died -> {:noreply, failed(state, session_id, %AttemptDiedError{reason: reason})}
    end
  end

  def handle_info({:EXIT, _pid, _reason}, state), do: {:noreply, state}

  defp start_attempt(state, session_id) do
    session = state.sessions[session_id]
    number = Map.get(state.numbers, session_id, 0) + 1
    attempt = %Attempt{session_id: session_id, number: number}

    {_pid, monitor} = Supervision.spawn_attempt(session.agent, session.input, attempt)

    %{
      state
      | attempts: Map.put(state.attempts, monitor, session_id),
        numbers: Map.put(state.numbers, session_id, number),
        sessions: Map.put(state.sessions, session_id, %{session | tries: session.tries + 1})
    }
  end

  defp complete(state, session_id, json) do
    session = state.sessions[session_id]
    Enum.each(session.waiting, &GenServer.reply(&1, {:ok, json}))
    # Only the output is needed now.
    put_in(state.sessions[session_id], %{session | output: json, waiting: [], input: nil})
  end

  defp failed(state, session_id, error) do
    %{tries: tries} = state.sessions[session_id]

    if tries < state.max_attempts and state.retry?.(error),
      do: start_attempt(state, session_id),
      else: give_up(state, session_id, %SessionFailedError{session_id: session_id, attempts: tries, cause: error})
  rescue
    # `:retry?` is the user's: if it raises, that ends this session and no other.
    broken -> give_up(state, session_id, broken)
  end

  defp give_up(state, session_id, error) do
    {session, sessions} = Map.pop!(state.sessions, session_id)
    Enum.each(session.waiting, &GenServer.reply(&1, {:error, error}))
    %{state | sessions: sessions}
  end
end
