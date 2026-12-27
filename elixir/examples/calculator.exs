# A live agent: an LLM on OpenCode Go solves a problem by writing programs that call four arithmetic tools.
# `mise run elixir:calculator "What is (17 + 4) * 3 - 8 / 2?"`; the model is OPENCODE_GO_MODEL's.
defmodule Calculator.OpenCodeGo do
  @moduledoc "A `:chat` function for models that OpenCode Go serves on its Responses API."
  alias Codemode.Session.{ChatError, Request}

  @url "https://opencode.ai/inference/go/openai/v1/responses"

  def chat(%Request{} = request) do
    response =
      Req.post(@url,
        auth: {:bearer, System.fetch_env!("OPENCODE_KEY")},
        # Go wants clients to name themselves, and one session id per conversation.
        headers: [{"user-agent", "codemode-elixir-examples/0.1.0"}, {"x-opencode-session", request.session_id}],
        json: %{
          model: System.get_env("OPENCODE_GO_MODEL", "subq-savant-1.4-free"),
          input: Enum.flat_map(request.messages, &items/1),
          tools: Enum.map(request.tools, &Map.put(&1, :type, "function")),
          reasoning: %{effort: "low"},
          store: false
        },
        receive_timeout: 180_000
      )

    case response do
      {:ok, %{status: 200, body: %{"output" => output}}} -> {:ok, answer(output)}
      {:ok, %{status: status, body: body}} -> {:error, %ChatError{message: "HTTP #{status}: #{inspect(body)}"}}
      {:error, error} -> {:error, error}
    end
  end

  defp items(%{"role" => "tool"} = message),
    do: [%{type: "function_call_output", call_id: message["tool_call_id"], output: message["content"]}]

  defp items(%{"role" => "assistant", "content" => text, "tool_calls" => calls}) do
    said = if text == "", do: [], else: [%{role: "assistant", content: text}]

    said ++
      for %{"id" => id, "name" => name, "arguments" => arguments} <- calls,
          do: %{type: "function_call", call_id: id, name: name, arguments: JSON.encode!(arguments)}
  end

  defp items(message), do: [message]

  defp answer(output) do
    text = for %{"type" => "message", "content" => parts} <- output, %{"text" => text} <- parts, into: "", do: text

    calls =
      for %{"type" => "function_call"} = call <- output,
          do: %{"id" => call["call_id"], "name" => call["name"], "arguments" => arguments(call["arguments"])}

    %{"content" => text, "tool_calls" => calls}
  end

  # What isn't JSON the agent answers with what the tool takes.
  defp arguments(json) do
    case JSON.decode(json) do
      {:ok, arguments} -> arguments
      {:error, _reason} -> json
    end
  end
end

defmodule Calculator do
  @moduledoc "The agent and its tools."
  alias Codemode.Tool

  def run(problem) do
    :telemetry.attach_many(
      __MODULE__,
      [[:codemode, :program, :stop], [:codemode, :tool, :stop]],
      &__MODULE__.show/4,
      nil
    )

    agent =
      Codemode.Session.new(Codemode.new(tools()),
        chat: &Calculator.OpenCodeGo.chat/1,
        system: "You are a calculator. Do all arithmetic with the tools, then answer in one short sentence."
      )

    IO.puts("> #{problem}")
    {:ok, answer} = Codemode.Session.run(agent, problem)
    IO.puts(answer)
  end

  def show([:codemode, :program, :stop], _measurements, metadata, _config),
    do: IO.puts("program:\n#{metadata.code}\nresult: #{render(metadata.result)}")

  def show([:codemode, :tool, :stop], _measurements, metadata, _config),
    do: IO.puts("  #{metadata.tool}(#{JSON.encode!(metadata.args)}) -> #{elem(metadata.result, 1)}")

  defp render({:ok, result}), do: Codemode.Result.render(result)
  defp render({:error, error}), do: Exception.message(error)

  defp tools do
    for {name, description, function} <- [
          {"plus", "Adds two numbers.", &+/2},
          {"minus", "Subtracts b from a.", &-/2},
          {"multiply", "Multiplies two numbers.", &*/2},
          {"divide", "Divides a by b.", &//2}
        ] do
      Tool.new(name, description,
        params: [a: :number, b: :number],
        result: :number,
        run: fn %{"a" => a, "b" => b} -> function.(a, b) end
      )
    end
  end
end

Calculator.run(
  case System.argv() do
    [problem] when problem != "" -> problem
    _none -> "What is (17 + 4) * 3 - 8 / 2, and what is that squared?"
  end
)
