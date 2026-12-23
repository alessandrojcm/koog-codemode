defmodule Codemode.Agent do
  @moduledoc """
  A small agent loop in code mode: ask the LLM, run the programs it writes, send back their results, until it answers.

      agent = Codemode.Agent.new(code_mode, chat: &MyApp.LLM.chat/1, system: "You are a calculator.")
      {:ok, text} = Codemode.Agent.run(agent, "What is 2 + 3 * 4?")

  It knows no LLM API: `:chat` gets a `Codemode.Agent.Request` and returns `{:ok, response}` or `{:error, exception}`.
  Messages are maps as JSON has them, close to the common chat format:

      %{"role" => "system" | "user", "content" => text}
      %{"role" => "assistant", "content" => text, "tool_calls" => [%{"id" => id, "name" => name, "arguments" => map}]}
      %{"role" => "tool", "tool_call_id" => id, "content" => text, "is_error" => boolean}

  and a response is the assistant's, whose `"tool_calls"` may be missing. The calls of one response run at the same time.

  Options:

  - `:chat`, required; `:system`, the system prompt; `:max_turns` (50), how often the LLM may be asked.
  - `:tools`: `Codemode.Tool`s the LLM may call directly, besides the code-mode tool.
  - `:output`: a `Codemode.Type`. The first program whose value has it ends the run with that value, not restated by the
    LLM; a text answer gets a reminder instead.
  - `:durable`, a `Codemode.Durable`, and `:checkpoints`, a `Codemode.Agent.CheckpointStore`: they go together. The
    conversation is saved after each step, so that a later attempt of the session goes on from there, with the same
    tool-call ids, and its unfinished program replays its journal.
  """
  alias Codemode.Agent.{CheckpointStore, Request}
  alias Codemode.{Durable, ProgramCall, Result, SetupError, Telemetry, Tool, Type}
  alias Codemode.Durable.Runs
  alias Codemode.Supervision.Attempt

  defmodule Request do
    @moduledoc "What `:chat` gets. `:tools` are definitions, with `:name`, `:description` and `:parameters`."
    @enforce_keys [:messages, :tools, :session_id]
    defstruct [:messages, :tools, :session_id]
    @type t :: %__MODULE__{messages: [map()], tools: [map()], session_id: String.t()}
  end

  defmodule ChatError do
    @moduledoc "The LLM could not be asked, or never got to an answer."
    defexception [:message]
  end

  @enforce_keys [:code_mode, :chat]
  defstruct [:code_mode, :chat, :system, :output, :durable, :checkpoints, tools: [], max_turns: 50]

  @type t :: %__MODULE__{
          code_mode: Codemode.t(),
          chat: (Request.t() -> {:ok, map()} | {:error, Exception.t()}),
          system: String.t() | nil,
          output: Type.t() | nil,
          durable: Durable.t() | nil,
          checkpoints: CheckpointStore.t() | nil,
          tools: [Tool.t()],
          max_turns: pos_integer()
        }

  @doc "An agent whose programs run in `code_mode`. Raises `Codemode.SetupError` for one that couldn't recover."
  @spec new(Codemode.t(), keyword()) :: t()
  def new(%Codemode{} = code_mode, opts) do
    agent = struct!(__MODULE__, [code_mode: code_mode] ++ opts)
    if agent.output, do: Type.validate!(agent.output)

    if agent.durable == nil != (agent.checkpoints == nil) do
      raise SetupError,
        message:
          "a durable agent needs both :durable and :checkpoints: without checkpoints a later attempt asks the LLM again, " <>
            "gets new tool-call ids, and replays no journal"
    end

    agent
  end

  @doc """
  Runs a session on `input` and returns `{:ok, output}`: the LLM's last text, or the value of type `:output`. Raises what
  ends the session, such as the exception `:chat` returned.

  `session` is a session id or the `Codemode.Supervision.Attempt` a supervisor gave, and random by default. `input` is
  the user's message, or anything else JSON has, which the user's message then holds as JSON. `Codemode.Input` functions
  get it.
  """
  @spec run(t(), term(), String.t() | Attempt.t()) :: {:ok, term()}
  def run(agent, input, session \\ random_session_id())

  def run(agent, input, session) when is_binary(session),
    do: run(agent, input, %Attempt{session_id: session, number: 1})

  def run(%__MODULE__{} = agent, input, %Attempt{} = attempt) do
    session = %{attempt: attempt, input: input}

    case restore(agent, attempt) do
      nil -> ask(agent, session, first_messages(agent, input), agent.max_turns)
      messages -> continue(agent, session, messages)
    end
  end

  defp random_session_id, do: "ses_" <> Base.encode16(:crypto.strong_rand_bytes(16), case: :lower)

  defp first_messages(agent, input) do
    text = if is_binary(input), do: input, else: JSON.encode!(input)
    system = if agent.system, do: [%{"role" => "system", "content" => agent.system}], else: []
    system ++ [user(text)]
  end

  defp user(text), do: %{"role" => "user", "content" => text}

  defp restore(%{checkpoints: nil}, _attempt), do: nil

  defp restore(agent, attempt) do
    case CheckpointStore.claim(agent.checkpoints, attempt.session_id, attempt.epoch || 0) do
      {:ok, messages} -> messages
      {:error, error} -> raise error
    end
  end

  defp continue(agent, session, messages) do
    turns = agent.max_turns - Enum.count(messages, &(&1["role"] == "assistant"))

    case List.last(messages) do
      %{"role" => "assistant"} = response -> answered(agent, session, messages, response, turns)
      _user_or_tool -> next(agent, session, messages, turns)
    end
  end

  defp ask(_agent, session, _messages, 0),
    do: raise(ChatError, message: "session #{session.attempt.session_id} got no answer within its :max_turns")

  defp ask(agent, session, messages, turns) do
    request = %Request{
      messages: messages,
      tools: [Codemode.definition(agent.code_mode) | Enum.map(agent.tools, &Tool.definition/1)],
      session_id: session.attempt.session_id
    }

    case agent.chat.(request) do
      {:ok, response} ->
        response = %{
          "role" => "assistant",
          "content" => response["content"] || "",
          "tool_calls" => response["tool_calls"] || []
        }

        messages = messages ++ [response]
        checkpoint(agent, session, messages)
        answered(agent, session, messages, response, turns - 1)

      {:error, error} ->
        raise error
    end
  end

  defp answered(%{output: nil}, _session, _messages, %{"tool_calls" => [], "content" => text}, _turns), do: {:ok, text}

  defp answered(agent, session, messages, %{"tool_calls" => []}, turns),
    do: ask(agent, session, messages ++ [user(reminder(agent))], turns)

  defp answered(agent, session, messages, %{"tool_calls" => calls}, turns) do
    check_ids(agent, messages, calls)
    results = run_calls(agent, session, calls)
    messages = messages ++ Enum.zip_with(calls, results, &tool_message/2)
    checkpoint(agent, session, messages)
    # The value is in the programs' results; if this attempt dies here, `next/4` finds it in them again.
    finish_or_ask(agent, session, messages, results, turns)
  end

  # The last step was tools' results. If they held the output, replaying the programs' recorded results finds it.
  defp next(%{output: type} = agent, session, messages, turns) when type != nil do
    {tool_messages, earlier} = messages |> Enum.reverse() |> Enum.split_while(&(&1["role"] == "tool"))

    case {tool_messages, earlier} do
      {[_ | _], [%{"tool_calls" => calls} | _]} ->
        finish_or_ask(agent, session, messages, run_calls(agent, session, programs(agent, calls)), turns)

      _no_results ->
        ask(agent, session, messages, turns)
    end
  end

  defp next(agent, session, messages, turns), do: ask(agent, session, messages, turns)

  defp programs(agent, calls), do: Enum.filter(calls, &(&1["name"] == agent.code_mode.name))

  defp finish_or_ask(%{output: nil} = agent, session, messages, _results, turns),
    do: ask(agent, session, messages, turns)

  defp finish_or_ask(agent, session, messages, results, turns) do
    value =
      Enum.find_value(results, fn
        {:program, result} -> with {:error, _reason} <- Result.fetch_value(result, agent.output), do: nil
        _direct -> nil
      end)

    value || ask(agent, session, messages, turns)
  end

  defp reminder(agent) do
    type = if agent.output == :unknown, do: "", else: ", of type `#{Type.typescript(agent.output)}`"

    "Do the task by calling #{agent.code_mode.name}, not in text: the value its program returns is the task's " <>
      "result#{type}."
  end

  # A program's run id is made from its call's id, so a repeated one would get the other call's result.
  defp check_ids(%{durable: nil}, _messages, _calls), do: :ok

  defp check_ids(agent, messages, calls) do
    used = for message <- messages, call <- message["tool_calls"] || [], do: call["id"]

    for %{"id" => id, "name" => name} <- Enum.map(calls, &Map.put_new(&1, "id", nil)) do
      cond do
        not is_binary(id) ->
          raise SetupError, message: "a durable agent needs tool-call ids: the LLM gave a #{name} call none"

        Enum.count(used, &(&1 == id)) > 1 ->
          raise SetupError,
            message:
              "a durable agent needs tool-call ids unique within a session: the #{name} call #{inspect(id)} has " <>
                "another's (code mode is #{agent.code_mode.name})"

        true ->
          :ok
      end
    end
  end

  # Each call in a task; what makes one unable to go on is raised here, which ends the others.
  defp run_calls(agent, session, calls) do
    context = Codemode.Context.capture()

    calls
    |> Task.async_stream(
      fn call ->
        Codemode.Context.restore(context)

        try do
          {:ok, run_call(agent, session, call)}
        rescue
          error -> {:raised, error, __STACKTRACE__}
        end
      end,
      max_concurrency: max(length(calls), 1),
      timeout: :infinity
    )
    |> Enum.map(fn
      {:ok, {:ok, result}} -> result
      {:ok, {:raised, error, stacktrace}} -> reraise error, stacktrace
    end)
  end

  defp run_call(agent, session, %{"name" => name} = call) do
    arguments = call["arguments"]

    cond do
      name != agent.code_mode.name ->
        call_directly(agent, session, call)

      match?(%{"code" => code} when is_binary(code), arguments) ->
        opts = [
          call_id: call["id"],
          session_id: session.attempt.session_id,
          attempt: session.attempt,
          durable: agent.durable,
          context: session.input
        ]

        {:program, Codemode.run(agent.code_mode, arguments["code"], opts)}

      true ->
        {:error, "#{name} takes one argument, code: the JavaScript program to run, a string."}
    end
  end

  defp call_directly(agent, session, %{"name" => name} = call) do
    case Enum.find(agent.tools, &(&1.name == name)) do
      nil ->
        names = Enum.map_join([agent.code_mode | agent.tools], ", ", & &1.name)
        {:error, "There is no tool #{name}. The tools are #{names}."}

      tool ->
        key = Runs.run_id(session.attempt.session_id, call["id"] || random_session_id())
        arguments = if is_map(call["arguments"]), do: call["arguments"], else: %{}
        Telemetry.tool(tool, arguments, %ProgramCall{run_id: key, call_key: key}, &Tool.call/3)
    end
  end

  defp tool_message(call, result) do
    {content, error?} =
      case result do
        {:program, %Result.Success{} = success} -> {Result.render(success), false}
        {:program, %Result.Failure{} = failure} -> {Result.render(failure), true}
        {:ok, json} -> {json, false}
        {:error, message} -> {message, true}
      end

    %{"role" => "tool", "tool_call_id" => call["id"], "content" => content, "is_error" => error?}
  end

  defp checkpoint(%{checkpoints: nil}, _session, _messages), do: :ok

  defp checkpoint(agent, session, messages) do
    %Attempt{session_id: session_id, epoch: epoch} = session.attempt

    case CheckpointStore.save(agent.checkpoints, session_id, epoch || 0, messages) do
      :ok -> :ok
      {:error, error} -> raise error
    end
  end
end
