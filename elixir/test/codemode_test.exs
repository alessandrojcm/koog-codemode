defmodule CodemodeTest do
  use ExUnit.Case, async: true

  alias Codemode.{Input, Result, Tool}
  alias Codemode.Result.{Call, Failure, Success}
  alias Codemode.Test.Tools

  defp run(program, tools \\ Tools.arithmetic(), opts \\ []) do
    {new, run} = Keyword.split(opts, [:limits, :inputs, :name])
    tools |> Codemode.new(new) |> Codemode.run!(program, run)
  end

  defp render(program, tools \\ Tools.arithmetic(), opts \\ []), do: program |> run(tools, opts) |> Result.render()

  defp nap(test \\ self()) do
    Tool.new("nap", "Sleeps.",
      params: [ms: :integer],
      result: :integer,
      run: fn %{"ms" => ms} ->
        send(test, {:nap, :start})
        Process.sleep(ms)
        send(test, {:nap, :stop})
        ms
      end
    )
  end

  describe "running a program" do
    test "it chains calls and its value keeps its keys' order" do
      program = "const [a, b] = await Promise.all([tools.plus({ a: 1, b: 2 }), tools.plus({ a: 3, b: 4 })])
        console.log('sum', a); return { z: await tools.multiply({ a, b }), a: [] }"
      assert %Success{value: %{"z" => 21, "a" => []}, value_json: ~s({"z":21,"a":[]}), logs: ["sum 3"]} = run(program)
      assert render(program) == ~s({"z":21,"a":[]}\n\nconsole output:\nsum 3)
      assert %Success{value: nil} = run("let x")
    end

    test "Promise.all runs tools at the same time" do
      test = self()

      meet =
        Tool.new("meet", "",
          params: [i: :integer],
          run: fn args ->
            send(test, {:here, self()})
            receive(do: (:go -> args["i"]))
          end
        )

      run = Task.async(fn -> run("return Promise.all([...Array(50).keys()].map(i => tools.meet({ i })))", [meet]) end)

      # Only once all 50 are here may any go.
      pids =
        for _ <- 1..50 do
          assert_receive {:here, pid}, 2_000
          pid
        end

      Enum.each(pids, &send(&1, :go))
      assert %Success{value: value} = Task.await(run)
      assert value == Enum.to_list(0..49)
    end

    test "every way a tool can fail is an Error the program can catch" do
      failing = [
        Tool.new("raises", "", run: fn _ -> raise "no" end),
        Tool.new("exits", "", run: fn _ -> exit(:bye) end),
        Tool.new("dies", "", run: fn _ -> Process.exit(self(), :kill) end),
        Tool.new("opaque", "", run: fn _ -> self() end),
        Tool.new("garbled", "", run: fn _ -> raise <<"bad ", 0xFF>> end)
      ]

      program =
        "const f = async t => { try { return await t({}) } catch (e) { return [e instanceof Error, e.message] } }
        return Promise.all([tools.raises, tools.exits, tools.dies, tools.opaque, tools.garbled].map(f))"

      assert %Success{value: value} = run(program, failing)

      assert [[true, "no"], [true, "exit: :bye"], [true, "the tool's process died: :killed"], [true, opaque], garbled] =
               value

      assert opaque =~ "JSON.Encoder"
      assert garbled == [true, "bad \uFFFD"]
    end

    test "a tool runs with its caller's Logger metadata and $callers, and learns where the call came from" do
      tool =
        Tool.new("who", "",
          run: fn _args, call ->
            %{
              logger: Logger.metadata()[:request],
              callers: inspect(Process.get(:"$callers")),
              index: call.call_index,
              key: call.call_key,
              by: call.code_mode_tool,
              id: call.code_mode_call_id,
              run: call.run_id
            }
          end
        )

      Logger.metadata(request: "r1")
      who = run("await tools.who(); return tools.who()", [tool], session_id: "a:b", call_id: "c1").value
      assert %{"logger" => "r1", "index" => 1, "by" => "run_code", "id" => "c1", "run" => "a\\:b:c1"} = who
      assert who["callers"] =~ inspect(self())
      assert who["key"] =~ ~r/\Aa\\:b:c1:[0-9a-f]{16}:1\z/
      assert run("return tools.who()", [tool]).value["run"] =~ ~r/\A[0-9a-f]{32}\z/
    end

    test "tools end with the program that never awaited them, and with their caller" do
      test = self()

      stuck =
        Tool.new("stuck", "",
          run: fn _ ->
            send(test, {:stuck, self()})
            Process.sleep(:infinity)
          end
        )

      ping = Tool.new("ping", "", run: fn _ -> Process.sleep(50) end)
      assert %Success{} = run("tools.stuck(); await tools.ping(); return 1", [stuck, ping])
      assert_receive {:stuck, pid}
      assert eventually(fn -> not Process.alive?(pid) end)

      caller = spawn(fn -> run("await tools.stuck()", [stuck], limits: [timeout: nil]) end)
      assert_receive {:stuck, pid}, 1_000
      Process.exit(caller, :kill)
      assert eventually(fn -> not Process.alive?(pid) end)
    end

    test "a program's text and a tool's result may hold anything" do
      echo = Tool.new("echo", "", params: [s: :string], result: :string, run: & &1["s"])
      assert run("return tools.echo({ s: '\\u0000 ☃ 😀' })", [echo]).value == "\0 ☃ 😀"
      assert %Success{} = run(<<"return '", 0xFF, "'">>, [])
    end
  end

  describe "a failed program" do
    test "lists the calls that completed, and the LLM reads them" do
      program = "await tools.plus({ b: 2, a: 1 })
        try { await tools.divide({ a: 1, b: 0 }) } catch (e) {}
        console.log('nearly done'); throw new Error('boom')"

      assert %Failure{kind: "ExecutionFailure", message: "Error: boom" <> _, limit: nil} = failure = run(program)

      assert failure.calls == [
               %Call{tool: "plus", args_json: ~s({"b":2,"a":1}), result_json: "3"},
               %Call{tool: "divide", args_json: ~s({"a":1,"b":0}), error: "Division by zero"}
             ]

      assert Result.render(failure) =~ """


             2 tool calls completed before the failure, and their effects took place; reuse their results instead of calling again:
             tools.plus({"b":2,"a":1}) returned 3
             tools.divide({"a":1,"b":0}) threw: Division by zero

             console output:
             nearly done\
             """
    end

    test "lists only the latest calls that fit, each cut" do
      calls =
        for i <- 0..199,
            do: %Call{
              tool: "fetch",
              args_json: ~s({"page":#{i}}),
              result_json: JSON.encode!(String.duplicate("x", i * 10))
            }

      text = Result.render(%Failure{kind: "ExecutionFailure", message: "Error: boom", calls: calls})
      ["ExecutionFailure: Error: boom", "", header | shown] = String.split(text, "\n")
      assert [_, omitted] = Regex.run(~r/\A200 tool calls completed .* \((\d+) earlier not shown\):\z/, header)
      assert length(shown) == 200 - String.to_integer(omitted)
      assert String.starts_with?(List.last(shown), ~s|tools.fetch({"page":199}) returned "xxx|)
      assert String.ends_with?(List.last(shown), "…")
      assert Enum.all?(shown, &(String.length(&1) <= 300))
      assert text |> String.length() < 4_300
    end

    test "that doesn't parse, or calls a tool that doesn't exist, says so" do
      assert %Failure{kind: "ParseError"} = run("return (")

      assert render("return tools.times({ a: 1 })") =~
               "ExecutionFailure: TypeError: tools.times is not a function. The tools are divide, minus, multiply, plus."

      assert render("return tools.times()", []) =~ "is not a function. There are no tools."

      assert %Failure{message: "TypeError: tools.plus takes one object of named arguments" <> _} =
               run("return tools.plus(1, 2)")
    end

    test "every result survives its journal's JSON" do
      for result <- [
            run("return { b: 1.5, a: [null] }"),
            run("console.log('x'); return 'é'"),
            run("await tools.plus({a:1,b:1}); try { await tools.divide({a:1,b:0}) } catch {}; throw 1"),
            run("while (true) {}", [], limits: [timeout: 20])
          ] do
        assert result |> Result.to_json() |> Result.from_json!() == result
      end

      # What the Kotlin library writes.
      assert %Failure{kind: "K", calls: [%Call{result_json: "3.0", error: nil}]} =
               Result.from_json!(
                 ~s({"type":"failure","kind":"K","message":"m","calls":[{"tool":"t","args":{},"result":3.0}]})
               )

      assert Result.to_json(run("return 1")) == ~s({"type":"success","value":1})
      for json <- ["1", "{}", ~s({"type":"other"})], do: assert_raise(ArgumentError, fn -> Result.from_json!(json) end)
    end

    test "a value is fetched by its type, fields it doesn't name being fine" do
      type = {:object, n: :integer}
      assert {:ok, %{"n" => 3}} = Result.fetch_value(run("return { n: 3, more: 1 }"), type)
      assert {:error, [~s|"value.n" is missing (number)|]} = Result.fetch_value(run("return {}"), type)
      assert {:error, %Failure{}} = Result.fetch_value(run("throw 1"), type)
    end
  end

  describe "arguments that don't match" do
    defp message(call, tools \\ Tools.arithmetic()),
      do: run("try { await #{call} } catch (e) { return e.message }", tools).value

    test "are named with their path and type, and the tool doesn't run" do
      item = {:object, name: :string, price: :number}

      total =
        Tool.new("total", "",
          params: [items: {:list, item}, discount: :integer, note: {:string, optional: true}],
          run: fn _ -> flunk("ran") end
        )

      prefix = "tools.plus({ a: number, b: number }) was called with arguments that don't match its signature: "
      assert message("tools.plus({ a: 1, b: 'two' })") == prefix <> ~s|"b" must be number, got "two" (string).|
      assert message("tools.plus({ a: 1, c: 2 })") == prefix <> ~s|"b" is missing (number); "c" is not an argument.|

      nested = message("tools.total({ items: [{ name: 'a', price: 1 }, { name: 'b', x: 1 }], discount: 0.5 })", [total])

      assert nested =~
               ~s|tools.total({ items: Array<{ name: string, price: number }>, discount: number, note?: string })|

      assert nested =~
               ~s|"items[1].price" is missing (number); "items[1].x" is not a field of { name: string, price: number }; "discount" must be an integer, got 0.5 (number).|
    end

    test "every type accepts what it should" do
      alias Codemode.Type

      ok =
        [string: "a", boolean: true, null: nil, number: 1.5, integer: 2, integer: 2.0, unknown: %{}] ++
          [{{:enum, ["a"]}, "a"}, {{:map, :integer}, %{"x" => 1}}, {{:union, [:string, :null]}, nil}]

      for {type, value} <- ok, do: assert(Type.mismatches(type, value, "v") == [])

      wrong =
        [string: 1, boolean: "true", null: 0, number: "1", integer: 1.5] ++
          [
            {{:enum, ["a"]}, "b"},
            {{:map, :integer}, %{"x" => "1"}},
            {{:union, [:string, :null]}, 1},
            {{:list, :string}, %{}}
          ]

      for {type, value} <- wrong, do: assert([_] = Type.mismatches(type, value, "v"))
      long = String.duplicate("x", 100)
      assert [message] = Type.mismatches(:number, long, "v")
      assert message =~ "xxx… (string)" and String.length(message) < 90
    end

    test "a tool or type that makes no sense is refused" do
      for type <- [:text, {:enum, []}, {:enum, [1]}, {:union, []}, {:list, :text}],
          do: assert_raise(ArgumentError, fn -> Tool.new("t", "", params: [a: type], run: & &1) end)

      assert_raise ArgumentError, fn -> Tool.new("t", "", []) end
      assert_raise ArgumentError, fn -> Codemode.new(Tools.arithmetic() ++ Tools.arithmetic()) end
      assert_raise ArgumentError, fn -> Codemode.new([Tool.new("run_code", "", run: & &1)]) end
    end
  end

  describe "the description" do
    test "gives each tool as a signature" do
      description = Codemode.new(Tools.arithmetic()).description

      assert description =~
               "- tools.plus({ a: number, b: number }): Promise<number> // Adds two numbers.\n    a: First operand.\n    b: Second operand.\n"

      deep = {:object, a: {:object, b: {:object, c: {:object, d: :integer}}}}

      reading =
        {:object,
         mood: {:enum, ["HAPPY", "SAD"]}, tags: {:list, :string}, note: {{:union, [:string, :null]}, optional: true}}

      signatures = %{
        reading => ~s[tools.t(): Promise<{ mood: "HAPPY" | "SAD", tags: Array<string>, note?: string | null }>],
        deep => "tools.t(): Promise<{ a: { b: { c: object } } }>",
        {:map, :number} => "tools.t(): Promise<Record<string, number>>",
        :unknown => "tools.t(): Promise<unknown>",
        {:object, []} => "tools.t(): Promise<{}>"
      }

      for {type, signature} <- signatures,
          do: assert(Codemode.new([Tool.new("t", "", result: type, run: & &1)]).description =~ "- #{signature}\n")
    end

    test "is a definition an LLM API takes" do
      assert %{name: "calc", description: "Runs a JavaScript program" <> _, parameters: parameters} =
               Codemode.definition(Codemode.new([], name: "calc"))

      assert %{"type" => "object", "required" => ["code"], "properties" => %{"code" => %{"type" => "string"}}} =
               parameters

      tool =
        Tool.new("t", "T.",
          params: [a: {{:enum, ["x"]}, description: "A."}, b: {{:list, :integer}, optional: true}],
          run: & &1
        )

      assert Tool.definition(tool).parameters == %{
               "type" => "object",
               "required" => ["a"],
               "additionalProperties" => false,
               "properties" => %{
                 "a" => %{"type" => "string", "enum" => ["x"], "description" => "A."},
                 "b" => %{"type" => "array", "items" => %{"type" => "integer"}}
               }
             }
    end
  end

  describe "inputs" do
    test "a program reads them from the global inputs, computed for each run" do
      words = Input.new("words", {:list, :string}, "The words.", &String.split/1)
      assert Codemode.new([], inputs: [words]).description =~ "- inputs.words: Array<string> // The words."
      assert run("return inputs.words.length", [], inputs: [words], context: "a b c").value == 3
      assert run("return inputs.words[0]", [], inputs: [words], context: "x y").value == "x"
      assert %Failure{} = run("return inputs.words")
    end

    test "names must be distinct identifiers" do
      assert_raise ArgumentError, fn -> Input.new("a-b", :string, "", & &1) end
      input = Input.new("a", :string, "", & &1)
      assert_raise ArgumentError, fn -> Codemode.new([], inputs: [input, input]) end
    end
  end

  describe "limits" do
    @spin "while (true) {}"
    @naps "let t = 0; for (let i = 0; i < 4; i++) t += await tools.nap({ ms: 100 }); return t"

    test "the wall clock counts waits on tools, and the CPU clock and a slice don't" do
      assert render(@naps, [nap()], limits: [timeout: 250]) =~
               ~r/\ATimeoutExceeded: Execution timed out after 250ms.\nLimit: timeout = 250ms, wall-clock time with tool waits included./

      cpu = [timeout: 250, clock: :thread_cpu]
      assert render(@naps, [nap()], limits: cpu) == "400"

      assert render(@spin, [], limits: cpu) =~
               "Limit: timeout = 250ms, CPU time, with tool waits allowed up to ten times the limit."

      slice = [timeout: nil, slice: 150]
      assert render(@naps, [nap()], limits: slice) == "400"

      assert render(@spin, [], limits: slice) ==
               "SliceExceeded: The program ran longer than 150ms without awaiting.\nLimit: slice = 150ms of computing between two tool results, wall-clock time with tool waits included."
    end

    test "steps and heap" do
      loop = &"let t = 0; for (let i = 0; i < #{&1}; i++) t += i; return t"
      assert render(loop.(100), [], limits: [max_steps: 10_000]) == "4950"

      assert render(loop.(1_000_000), [], limits: [max_steps: 10_000]) ==
               "StepExceeded: The program ran more than 10000 steps.\nLimit: max_steps = 10000."

      assert render("const a = []; while (true) a.push({ i: a.length })", [], limits: [max_heap_bytes: 1_048_576]) =~
               "\nLimit: max_heap_bytes = 1048576."
    end

    test "max_tool_calls refuses the calls past it without running them" do
      calls = &"for (let i = 0; i < #{&1}; i++) await tools.nap({ ms: 1 }); return #{&1}"
      assert render(calls.(2), [nap()], limits: [max_tool_calls: 2]) == "2"
      for _ <- 1..2, do: assert_received({:nap, :start})
      text = render(calls.(3), [nap()], limits: [max_tool_calls: 2])
      assert text =~ "ToolCallLimitExceeded: Error: The program made more than 2 tool calls; tools.nap was not called."
      assert text =~ "\nLimit: max_tool_calls = 2 per program.\n\n2 tool calls completed"
      for _ <- 1..2, do: assert_received({:nap, :start})
      refute_received {:nap, :start}
    end

    test "max_concurrent_tool_calls holds the calls past it until others finish" do
      program = "return (await Promise.all(Array.from({ length: 12 }, () => tools.nap({ ms: 20 })))).length"
      assert render(program, [nap()], limits: [max_concurrent_tool_calls: 3]) == "12"
      {:messages, messages} = Process.info(self(), :messages)
      steps = for {:nap, step} <- messages, do: if(step == :start, do: 1, else: -1)
      assert Enum.sum(steps) == 0
      assert steps |> Enum.scan(&+/2) |> Enum.max() == 3
    end

    test "must make sense" do
      for bad <- [
            [timeout: 0],
            [slice: 0.5],
            [max_steps: 0],
            [max_heap_bytes: 0],
            [max_tool_calls: -1],
            [max_concurrent_tool_calls: 0],
            [clock: :sun]
          ],
          do: assert_raise(ArgumentError, fn -> Codemode.new([], limits: bad) end)

      assert_raise KeyError, fn -> Codemode.new([], limits: [tiemout: 1]) end
    end
  end

  def eventually(check, tries \\ 100) do
    cond do
      check.() -> true
      tries == 0 -> false
      true -> Process.sleep(20) && eventually(check, tries - 1)
    end
  end
end

defmodule Codemode.NodeTest do
  # Not async: it looks at the whole node's CPU time and native runs.
  use ExUnit.Case

  alias Codemode.{Native, Tool}

  test "hostile programs fail without taking the node down" do
    code_mode = Codemode.new([], limits: [timeout: 5_000, max_heap_bytes: 64 * 1024 * 1024])

    for code <- [
          "const a = []; while (true) a.push('x'.repeat(1000) + a.length)",
          "const f = () => f() + 1; return f()",
          "let a = []; for (let i = 0; i < 1e6; i++) a = [a]; return a"
        ],
        do: assert(%Codemode.Result.Failure{} = Codemode.run!(code_mode, code))
  end

  test "killing the process that started a run ends it, waiting or computing" do
    test = self()
    called = Tool.new("called", "", run: fn _ -> send(test, :called) end)
    wait = Tool.new("wait", "", run: fn _ -> Process.sleep(:infinity) end)
    code_mode = Codemode.new([called, wait], limits: [timeout: nil])
    assert CodemodeTest.eventually(fn -> Native.active_runs() == 0 end)

    for rest <- ["await tools.wait({})", "while (true) {}"] do
      owner = spawn(fn -> Codemode.run!(code_mode, "await tools.called({}); #{rest}") end)
      assert_receive :called, 1000
      Process.sleep(50)
      assert Native.active_runs() == 1
      Process.exit(owner, :kill)
      assert CodemodeTest.eventually(fn -> Native.active_runs() == 0 end)

      # The runtime's worker thread has stopped computing too.
      :erlang.statistics(:runtime)
      Process.sleep(400)
      {_, cpu_ms} = :erlang.statistics(:runtime)
      assert cpu_ms < 200, "#{rest}: #{cpu_ms} ms of CPU in 400 ms"
    end
  end
end
