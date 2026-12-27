defmodule Codemode.Session do
  @moduledoc """
  An agent's session in code mode: ask the LLM, run the programs it writes, send back their results, until it answers.
  The struct says how; any number of sessions, each with an id of its own, can run with it.

      session = Codemode.Session.new(code_mode, chat: &MyApp.LLM.chat/1, system: "You are a calculator.")
      {:ok, text} = Codemode.Session.run(session, "What is 2 + 3 * 4?")

  It knows no LLM API: `:chat` gets a `Codemode.Session.Request` and returns `{:ok, response}` or `{:error, exception}`.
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
  - `:durable`, a `Codemode.Durable`, and `:checkpoints`, a `Codemode.Session.CheckpointStore`: they go together. The
    conversation is saved after each step, so that a later attempt of the session goes on from there, with the same
    tool-call ids, and its unfinished program replays its journal.
  """
  alias Codemode.Session.{CheckpointStore, Request}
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

  @doc "A session whose programs run in `code_mode`. Raises `Codemode.SetupError` for one that couldn't recover."
  @spec new(Codemode.t(), keyword()) :: t()
  def new(%Codemode{} = code_mode, opts) do
    session = struct!(__MODULE__, [code_mode: code_mode] ++ opts)
    if session.output, do: Type.validate!(session.output)

    if session.durable == nil != (session.checkpoints == nil) do
      raise SetupError,
        message:
          "a durable session needs both :durable and :checkpoints: without checkpoints a later attempt asks the LLM again, " <>
            "gets new tool-call ids, and replays no journal"
    end

    session
  end

  @doc """
  Runs a session on `input`: `{:ok, output}` with the LLM's last text, or the value of type `:output`, or
  `{:error, exception}` with what ended it, such as the exception `:chat` returned.

  `id` is a session id or the `Codemode.Supervision.Attempt` a supervisor gave, and random by default. `input` is the
  user's message, or anything else JSON has, which the user's message then holds as JSON. `Codemode.Input` functions
  get it.
  """
  @spec run(t(), term(), String.t() | Attempt.t()) :: {:ok, term()} | {:error, Exception.t()}
  def run(session, input, id \\ random_id())

  def run(session, input, id) when is_binary(id), do: run(session, input, %Attempt{session_id: id, number: 1})

  def run(%__MODULE__{} = session, input, %Attempt{} = attempt) do
    current = %{attempt: attempt, input: input}

    case restore(session, attempt) do
      {:ok, nil} -> ask(session, current, first_messages(session, input), session.max_turns)
      {:ok, messages} -> continue(session, current, messages)
      {:error, error} -> {:error, error}
    end
  end

  @doc "As `run/3`, but returns the output itself, as a supervised agent does, and raises the exception."
  @spec run!(t(), term(), String.t() | Attempt.t()) :: term()
  def run!(session, input, id \\ random_id()) do
    case run(session, input, id) do
      {:ok, output} -> output
      {:error, error} -> raise error
    end
  end

  defp random_id, do: "ses_" <> Base.encode16(:crypto.strong_rand_bytes(16), case: :lower)

  defp first_messages(session, input) do
    text = if is_binary(input), do: input, else: JSON.encode!(input)
    system = if session.system, do: [%{"role" => "system", "content" => session.system}], else: []
    system ++ [user(text)]
  end

  defp user(text), do: %{"role" => "user", "content" => text}

  defp restore(%{checkpoints: nil}, _attempt), do: {:ok, nil}

  defp restore(session, attempt),
    do: CheckpointStore.claim(session.checkpoints, attempt.session_id, attempt.epoch || 0)

  defp continue(session, current, messages) do
    turns = session.max_turns - Enum.count(messages, &(&1["role"] == "assistant"))

    case List.last(messages) do
      %{"role" => "assistant"} = response -> answered(session, current, messages, response, turns)
      _user_or_tool -> next(session, current, messages, turns)
    end
  end

  defp ask(_session, current, _messages, 0) do
    message = "session #{current.attempt.session_id} got no answer within its :max_turns"
    {:error, %ChatError{message: message}}
  end

  defp ask(session, current, messages, turns) do
    request = %Request{
      messages: messages,
      tools: [Codemode.definition(session.code_mode) | Enum.map(session.tools, &Tool.definition/1)],
      session_id: current.attempt.session_id
    }

    with {:ok, answer} <- session.chat.(request),
         response = response(answer),
         messages = messages ++ [response],
         :ok <- checkpoint(session, current, messages),
         do: answered(session, current, messages, response, turns - 1)
  end

  defp response(answer),
    do: %{"role" => "assistant", "content" => answer["content"] || "", "tool_calls" => answer["tool_calls"] || []}

  defp answered(%{output: nil}, _current, _messages, %{"tool_calls" => [], "content" => text}, _turns), do: {:ok, text}

  defp answered(session, current, messages, %{"tool_calls" => []}, turns),
    do: ask(session, current, messages ++ [user(reminder(session))], turns)

  defp answered(session, current, messages, %{"tool_calls" => calls}, turns) do
    with :ok <- check_ids(session, messages, calls),
         {:ok, results} <- run_calls(session, current, calls),
         messages = messages ++ Enum.zip_with(calls, results, &tool_message/2),
         :ok <- checkpoint(session, current, messages) do
      # The value is in the programs' results; if this attempt dies here, `next/4` finds it in them again.
      finish_or_ask(session, current, messages, results, turns)
    end
  end

  # The last step was tools' results. If they held the output, replaying the programs' recorded results finds it.
  defp next(%{output: type} = session, current, messages, turns) when type != nil do
    {tool_messages, earlier} = messages |> Enum.reverse() |> Enum.split_while(&(&1["role"] == "tool"))

    case {tool_messages, earlier} do
      {[_ | _], [%{"tool_calls" => calls} | _]} ->
        with {:ok, results} <- run_calls(session, current, programs(session, calls)),
             do: finish_or_ask(session, current, messages, results, turns)

      _no_results ->
        ask(session, current, messages, turns)
    end
  end

  defp next(session, current, messages, turns), do: ask(session, current, messages, turns)

  defp programs(session, calls), do: Enum.filter(calls, &(&1["name"] == session.code_mode.name))

  defp finish_or_ask(%{output: nil} = session, current, messages, _results, turns),
    do: ask(session, current, messages, turns)

  defp finish_or_ask(session, current, messages, results, turns) do
    value =
      Enum.find_value(results, fn
        {:program, result} -> with {:error, _reason} <- Result.fetch_value(result, session.output), do: nil
        _direct -> nil
      end)

    value || ask(session, current, messages, turns)
  end

  defp reminder(session) do
    type = if session.output == :unknown, do: "", else: ", of type `#{Type.typescript(session.output)}`"

    "Do the task by calling #{session.code_mode.name}, not in text: the value its program returns is the task's " <>
      "result#{type}."
  end

  # A program's run id is made from its call's id, so a repeated one would get the other call's result.
  defp check_ids(%{durable: nil}, _messages, _calls), do: :ok

  defp check_ids(session, messages, calls) do
    used = for message <- messages, call <- message["tool_calls"] || [], do: call["id"]

    Enum.find_value(calls, :ok, fn %{"name" => name} = call ->
      id = call["id"]

      cond do
        not is_binary(id) ->
          {:error, %SetupError{message: "a durable session needs tool-call ids: the LLM gave a #{name} call none"}}

        Enum.count(used, &(&1 == id)) > 1 ->
          message =
            "a durable session needs tool-call ids unique within it: the #{name} call #{inspect(id)} has another's " <>
              "(code mode is #{session.code_mode.name})"

          {:error, %SetupError{message: message}}

        true ->
          nil
      end
    end)
  end

  # Each call in a task. The first that can't go on ends the others.
  defp run_calls(session, current, calls) do
    context = Codemode.Context.capture()

    calls
    |> Task.async_stream(
      fn call ->
        Codemode.Context.restore(context)

        try do
          run_call(session, current, call)
        rescue
          error -> {:raised, error, __STACKTRACE__}
        end
      end,
      max_concurrency: max(length(calls), 1),
      timeout: :infinity
    )
    |> Enum.reduce_while({:ok, []}, fn
      {:ok, {:ok, result}}, {:ok, results} -> {:cont, {:ok, [result | results]}}
      {:ok, {:error, error}}, _results -> {:halt, {:error, error}}
      {:ok, {:raised, error, stacktrace}}, _results -> reraise error, stacktrace
    end)
    |> in_order()
  end

  defp in_order({:ok, results}), do: {:ok, Enum.reverse(results)}
  defp in_order({:error, error}), do: {:error, error}

  # `{:ok, result}`, with a result as `tool_message/2` takes it, or `{:error, exception}`.
  defp run_call(session, current, %{"name" => name} = call) do
    arguments = call["arguments"]

    cond do
      name != session.code_mode.name ->
        {:ok, call_directly(session, current, call)}

      match?(%{"code" => code} when is_binary(code), arguments) ->
        opts = [
          call_id: call["id"],
          session_id: current.attempt.session_id,
          attempt: current.attempt,
          durable: session.durable,
          context: current.input
        ]

        with {:ok, result} <- Codemode.run(session.code_mode, arguments["code"], opts), do: {:ok, {:program, result}}

      true ->
        {:ok, {:error, "#{name} takes one argument, code: the JavaScript program to run, a string."}}
    end
  end

  defp call_directly(session, current, %{"name" => name} = call) do
    case Enum.find(session.tools, &(&1.name == name)) do
      nil ->
        names = Enum.map_join([session.code_mode | session.tools], ", ", & &1.name)
        {:error, "There is no tool #{name}. The tools are #{names}."}

      tool ->
        key = Runs.run_id(current.attempt.session_id, call["id"] || random_id())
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

  defp checkpoint(%{checkpoints: nil}, _current, _messages), do: :ok

  defp checkpoint(session, current, messages) do
    %Attempt{session_id: session_id, epoch: epoch} = current.attempt

    CheckpointStore.save(session.checkpoints, session_id, epoch || 0, messages)
  end
end
