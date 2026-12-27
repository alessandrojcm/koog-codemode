defmodule Codemode.Telemetry do
  @moduledoc """
  The `:telemetry` events:

  - `[:codemode, :program, :start | :stop | :exception]`, a `:telemetry.span/3` around each `Codemode.run/3`, in its
    process. Metadata: `:tool` (the code-mode tool's name), `:code`, `:session_id`, `:call_id`, and on stop
    `:result`, what `Codemode.run/3` returns: `{:ok, result}`, also for a program that failed, or `{:error, exception}`.
  - `[:codemode, :tool, :start | :stop]`, around each tool call a program makes, in the process running it. Metadata:
    `:tool`, `:args`, `:program_call` (a `Codemode.ProgramCall`), and on stop `:result`: `{:ok, json}` or
    `{:error, message}`. Replayed calls don't run, so they emit none.
  - `[:codemode, :durable, :stop]`, once per execution of a durable run, before its program's `:stop`.
    Metadata: `:report`, a `Codemode.Durable.Report`.

  `Codemode.OpenTelemetry` turns them into spans.
  """

  @doc false
  def tool(tool, args, origin, call) do
    metadata = %{tool: tool.name, args: args, program_call: origin}

    :telemetry.span([:codemode, :tool], metadata, fn ->
      result = call.(tool, args, origin)
      {result, Map.put(metadata, :result, result)}
    end)
  end

  @doc false
  def program(metadata, run) do
    :telemetry.span([:codemode, :program], metadata, fn ->
      result = run.()
      {result, Map.put(metadata, :result, result)}
    end)
  end

  @doc false
  def durable(report), do: :telemetry.execute([:codemode, :durable, :stop], %{}, %{report: report})
end
