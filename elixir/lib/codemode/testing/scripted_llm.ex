defmodule Codemode.Testing.ScriptedLLM do
  @moduledoc """
  An LLM for tests of a `Codemode.Session`: it answers from what the conversation holds, never from a network, so a later
  attempt of a session gets the answer the script has for that point.

      chat = Codemode.Testing.ScriptedLLM.chat([
        {:program, "return tools.plus({ a: 1, b: 2 })"},
        fn request -> List.last(request.messages)["content"] end
      ])

  The answer to the `n`th request is the script's `n`th step: text, `{:program, code}`, a list of tool calls, or a
  function of the `Codemode.Session.Request` that returns one of those.
  """
  alias Codemode.Session.Request

  @type answer :: String.t() | {:program, String.t()} | [map()]
  @type step :: answer() | (Request.t() -> answer())

  @doc "A `:chat` function that follows `script`."
  @spec chat([step()]) :: (Request.t() -> {:ok, map()} | {:error, Exception.t()})
  def chat(script) do
    fn %Request{} = request ->
      turn = Enum.count(request.messages, &(&1["role"] == "assistant"))

      case Enum.at(script, turn) do
        nil -> {:error, %RuntimeError{message: "the script has no step #{turn + 1}"}}
        step when is_function(step) -> {:ok, response(step.(request), turn)}
        step -> {:ok, response(step, turn)}
      end
    end
  end

  defp response(text, _turn) when is_binary(text), do: %{"content" => text}
  defp response(calls, _turn) when is_list(calls), do: %{"content" => "", "tool_calls" => calls}

  defp response({:program, code}, turn),
    do: response([%{"id" => "call-#{turn + 1}", "name" => "run_code", "arguments" => %{"code" => code}}], turn)
end
