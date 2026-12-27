if Code.ensure_loaded?(OpenTelemetry.Tracer) do
  defmodule Codemode.OpenTelemetry do
    @moduledoc """
    OpenTelemetry spans for code mode, from its telemetry events. Call `setup/0` once, when the application starts; it
    needs `:opentelemetry_api`, and the SDK to export anything.

    Each `Codemode.run/3` is an `execute_tool <code-mode tool>` span, a child of the caller's current span, and each
    tool call its program makes an `execute_tool <tool>` child of that. A durable run's span says what was replayed,
    since replayed calls have no spans: `codemode.run.id`, `codemode.run.epoch`, `codemode.run.resumed_from_snapshot`,
    `codemode.run.replayed_calls`, `codemode.run.live_calls` and `codemode.run.recorded_result`.
    """
    require OpenTelemetry.Tracer, as: Tracer

    alias Codemode.Result

    @events for span <- [:program, :tool], step <- [:start, :stop, :exception], do: [:codemode, span, step]

    @doc "Attaches the telemetry handlers. `{:error, :already_exists}` if they are attached."
    @spec setup() :: :ok | {:error, :already_exists}
    def setup do
      :telemetry.attach_many(__MODULE__, [[:codemode, :durable, :stop] | @events], &__MODULE__.handle/4, nil)
    end

    @doc false
    def handle([:codemode, kind, :start], _measurements, metadata, _config) do
      parent = OpenTelemetry.Ctx.get_current()
      span = Tracer.start_span("execute_tool #{metadata.tool}", %{attributes: attributes(kind, metadata)})
      Tracer.set_current_span(span)
      Process.put({__MODULE__, metadata.telemetry_span_context}, parent)
    end

    def handle([:codemode, :durable, :stop], _measurements, %{report: report}, _config) do
      Tracer.set_attributes(
        for {key, value} <- [
              {"codemode.run.id", report.run_id},
              {"codemode.run.epoch", report.epoch},
              {"codemode.run.resumed_from_snapshot", report.resumed_from_snapshot},
              {"codemode.run.replayed_calls", report.replayed_calls},
              {"codemode.run.live_calls", report.live_calls},
              {"codemode.run.recorded_result", report.returned_recorded_result}
            ],
            value != nil,
            do: {key, value}
      )
    end

    def handle([:codemode, _kind, step], _measurements, metadata, _config) do
      case failure(step, metadata) do
        nil -> :ok
        message -> Tracer.set_status(:error, message)
      end

      Tracer.end_span()

      case Process.delete({__MODULE__, metadata.telemetry_span_context}) do
        nil -> :ok
        parent -> OpenTelemetry.Ctx.attach(parent)
      end
    end

    defp failure(:exception, %{reason: reason}),
      do: if(is_exception(reason), do: Exception.message(reason), else: inspect(reason))

    defp failure(:stop, %{result: {:error, error}}) when is_exception(error), do: Exception.message(error)
    defp failure(:stop, %{result: {:error, message}}), do: message
    defp failure(:stop, %{result: {:ok, %Result.Failure{} = failure}}), do: "#{failure.kind}: #{failure.message}"
    defp failure(:stop, _metadata), do: nil

    defp attributes(kind, metadata) do
      call_id = if kind == :program, do: metadata.call_id, else: metadata.program_call.call_key
      base = [{"gen_ai.operation.name", "execute_tool"}, {"gen_ai.tool.name", metadata.tool}]
      if call_id, do: [{"gen_ai.tool.call.id", call_id} | base], else: base
    end
  end
end
