defmodule Codemode.OpenTelemetryTest do
  # Not async: the exporter is the node's.
  use ExUnit.Case

  require OpenTelemetry.Tracer, as: Tracer
  require Record

  alias Codemode.{Durable, Tool}
  alias Codemode.Durable.InMemoryJournalStore
  alias Codemode.Test.Tools

  Record.defrecordp(:span, Record.extract(:span, from_lib: "opentelemetry/include/otel_span.hrl"))

  setup do
    :otel_simple_processor.set_exporter(:otel_exporter_pid, self())
    :ok = Codemode.OpenTelemetry.setup()
    on_exit(fn -> :telemetry.detach(Codemode.OpenTelemetry) end)
  end

  defp finished(name) do
    assert_receive {:span, span(name: ^name) = span}, 2_000
    span
  end

  defp attributes(span), do: span |> span(:attributes) |> :otel_attributes.map()

  test "a program's calls are children of its span, and a tool's own spans of the call's" do
    inner = Tool.new("inner", "", run: fn _ -> Tracer.with_span("query", do: 1) end)

    Tracer.with_span "agent" do
      Codemode.run!(
        Codemode.new([inner | Tools.arithmetic()]),
        "await tools.inner(); await tools.divide({ a: 1, b: 0 })",
        call_id: "c1"
      )

      assert Tracer.current_span_ctx() |> OpenTelemetry.Span.span_id() != :undefined
    end

    [query, inner, divide, program, agent] =
      for name <- ["query", "execute_tool inner", "execute_tool divide", "execute_tool run_code", "agent"],
          do: finished(name)

    for {child, parent} <- [{query, inner}, {inner, program}, {divide, program}, {program, agent}],
        do: assert(span(child, :parent_span_id) == span(parent, :span_id))

    assert %{"gen_ai.tool.name": "run_code", "gen_ai.tool.call.id": "c1"} =
             Map.new(attributes(program), fn {k, v} -> {String.to_atom(to_string(k)), v} end)

    assert {:status, :error, "Division by zero"} = span(divide, :status)
    assert {:status, :error, "ExecutionFailure: " <> _} = span(program, :status)
  end

  test "a durable run's span says what was replayed" do
    durable = Durable.new(journal: InMemoryJournalStore.new(start_supervised!(InMemoryJournalStore)))
    opts = [durable: durable, session_id: "s", call_id: "c"]
    code_mode = Codemode.new(Tools.arithmetic())

    for recorded <- [false, true] do
      Codemode.run!(code_mode, "return tools.plus({ a: 1, b: 2 })", opts)
      attributes = "execute_tool run_code" |> finished() |> attributes() |> Map.new(fn {k, v} -> {to_string(k), v} end)
      assert attributes["codemode.run.id"] == "s:c"
      assert attributes["codemode.run.recorded_result"] == recorded
      assert attributes["codemode.run.live_calls"] == if(recorded, do: 0, else: 1)
    end
  end

  test "a run that couldn't go on is a failed span" do
    durable = Durable.new(journal: InMemoryJournalStore.new(start_supervised!(InMemoryJournalStore)))
    assert {:error, error} = Codemode.run(Codemode.new([]), "return 1", durable: durable)
    message = Exception.message(error)
    assert {:status, :error, ^message} = "execute_tool run_code" |> finished() |> span(:status)
  end
end
