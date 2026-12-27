defmodule Codemode.Description do
  @moduledoc false
  # What the LLM reads about a code-mode tool: what a program is, its tools as signatures, and its inputs.
  alias Codemode.{Tool, Type}

  def render(tools, inputs) do
    Enum.join(
      [
        "Runs a JavaScript program and returns its completion value as JSON; top-level `await` and `return` work.",
        "The program has no I/O. It reaches the outside only through these async functions, each taking one object of " <>
          "named arguments:"
      ] ++
        Enum.map(tools, &tool/1) ++
        inputs(inputs) ++
        [
          "Write one program for the whole task, running independent calls together with `Promise.all`. A tool's error " <>
            "is thrown in the program. `console.log` output is returned too, even if the program fails; a failed " <>
            "program's result also lists the tool calls that completed before it failed."
        ],
      "\n"
    )
  end

  defp tool(tool) do
    {optional, required} = Enum.split_with(tool.params, & &1.optional)
    params = for param <- required ++ optional, param.description != "", do: "\n    #{param.name}: #{param.description}"
    "- #{Tool.signature(tool)}: Promise<#{Type.result_typescript(tool.result)}>#{comment(tool.description)}#{params}"
  end

  defp inputs([]), do: []

  defp inputs(inputs) do
    [
      "The program has these inputs in the read-only global `inputs`. Read them from there instead of writing their " <>
        "values into the program:"
      | for(i <- inputs, do: "- inputs.#{i.name}: #{Type.result_typescript(i.type)}#{comment(i.description)}")
    ]
  end

  defp comment(""), do: ""
  defp comment(description), do: " // #{description}"
end
