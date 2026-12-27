defmodule Codemode.Context do
  @moduledoc false
  # What a tool call's process takes over from the process that called `Codemode.run/3`: its Logger metadata, its
  # `$callers` (which test libraries follow), and its OpenTelemetry context, if that is there.

  def capture do
    %{callers: [self() | Process.get(:"$callers", [])], logger: Logger.metadata(), otel: otel_current()}
  end

  def restore(context) do
    Process.put(:"$callers", context.callers)
    Logger.metadata(context.logger)
    otel_attach(context.otel)
    :ok
  end

  if Code.ensure_loaded?(OpenTelemetry.Ctx) do
    defp otel_current, do: OpenTelemetry.Ctx.get_current()
    defp otel_attach(context), do: OpenTelemetry.Ctx.attach(context)
  else
    defp otel_current, do: nil
    defp otel_attach(_context), do: nil
  end
end
