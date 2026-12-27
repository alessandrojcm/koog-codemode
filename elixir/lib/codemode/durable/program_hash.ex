defmodule Codemode.Durable.ProgramHash do
  @moduledoc false
  # SHA-256 of what a replay must find unchanged: the program, its tools' names and parameters (names, types, whether
  # required) and its inputs' values. Descriptions and result types are left out, and no order counts, so rewording a
  # tool's documentation doesn't strand its runs.
  alias Codemode.{Json, Type}

  def compute(code, tools, inputs_json) do
    %{
      "program" => code,
      "tools" => tools |> Enum.sort_by(& &1.name) |> Enum.map(&%{"name" => &1.name, "params" => fields(&1.params)}),
      "inputs" => inputs_json
    }
    |> Json.encode_ordered!()
    |> then(&:crypto.hash(:sha256, &1))
    |> Base.encode16(case: :lower)
  end

  defp fields(fields), do: Map.new(fields, &{&1.name, [not &1.optional, type(&1.type)]})

  defp type(scalar) when is_atom(scalar), do: Atom.to_string(scalar)
  defp type({:enum, values}), do: %{"enum" => Enum.sort(values)}
  defp type({:list, item}), do: %{"list" => type(item)}
  defp type({:map, value}), do: %{"map" => type(value)}
  defp type({:union, types}), do: %{"union" => types |> Enum.map(&type/1) |> Enum.sort()}
  defp type({:object, fields}), do: %{"object" => fields |> Type.fields() |> fields()}
end
