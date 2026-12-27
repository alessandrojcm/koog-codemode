defmodule Codemode.Test.Tools do
  @moduledoc "Tools the tests' programs call."
  alias Codemode.Tool

  def arithmetic do
    params = [a: {:number, description: "First operand."}, b: {:number, description: "Second operand."}]
    tool = &Tool.new(&1, &2, params: params, result: :number, run: fn %{"a" => a, "b" => b} -> &3.(a, b) end)

    [
      tool.("divide", "Divides a by b.", fn
        _a, 0 -> raise ArgumentError, "Division by zero"
        a, b -> a / b
      end),
      tool.("minus", "Subtracts b from a.", &(&1 - &2)),
      tool.("multiply", "Multiplies two numbers.", &(&1 * &2)),
      tool.("plus", "Adds two numbers.", &(&1 + &2))
    ]
  end

  @doc "`step({ i })`: tells `test` that it runs, waits to be told `:go`, and returns `i * 10`."
  def step(test) do
    Tool.new("step", "Takes a step.",
      params: [i: :number],
      result: :number,
      run: fn %{"i" => i}, call ->
        send(test, {:step, i, self(), call})
        receive(do: (:go -> i * 10))
      end
    )
  end
end
