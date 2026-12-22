defmodule Codemode do
  @moduledoc """
  Runs a JavaScript program that calls Elixir functions as `tools.<name>({...})`.

  `run/3` is the plain version: the calling process owns the run and serves its tool calls. `Codemode.Durable` survives
  crashes.
  """
  alias Codemode.Native

  @type tool :: (map() -> term())

  @doc """
  Runs `code` with `tools`, a map of name to one-argument function, each call in a task of its own, so `Promise.all`
  runs them concurrently. A tool that raises is a thrown `Error` in the program.

  Options: `:limits` (see `Codemode.Native.limits/1`) and `:bindings`, a map of read-only globals.
  """
  @spec run(String.t(), %{String.t() => tool()}, keyword()) ::
          {:ok, term(), [String.t()]} | {:error, {String.t(), String.t()}, [String.t()]}
  def run(code, tools, opts \\ []) do
    id = System.unique_integer([:positive])

    {:ok, run} =
      Native.start(%{
        id: id,
        code: code,
        run_id: "run-#{id}",
        bindings_json: opts[:bindings] && JSON.encode!(opts[:bindings]),
        tool_names: Map.keys(tools),
        limits: Native.limits(opts[:limits] || []),
        determinism: nil,
        durable: nil
      })

    serve(run, id, tools)
  end

  defp serve(run, id, tools) do
    receive do
      {:codemode_call, ^id, token, _call_key, name, args_json} ->
        spawn_link(fn -> Native.reply(run, token, nil, call_tool(fn args -> tools[name].(args) end, args_json)) end)
        serve(run, id, tools)

      {:codemode_done, ^id, %{error: nil} = done} ->
        {:ok, JSON.decode!(done.value_json), done.logs}

      {:codemode_done, ^id, done} ->
        {:error, done.error, done.logs}
    end
  end

  @doc false
  # Every way a tool can fail becomes an answer: a call left without one would hang its program.
  def call_tool(fun, args_json) do
    {:ok, args_json |> JSON.decode!() |> fun.() |> JSON.encode!()}
  rescue
    error -> {:error, Exception.message(error)}
  catch
    kind, reason -> {:error, "#{kind}: #{inspect(reason)}"}
  end
end
