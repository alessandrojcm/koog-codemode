defmodule Codemode.Input do
  @moduledoc """
  A value programs read as `inputs.<name>`, so that data the caller already holds reaches a program without the LLM
  copying it into the program's source, which costs output tokens and risks a misquote:

      Codemode.Input.new("sentences", {:list, :string}, "The document's sentences, in order.", fn document ->
        String.split(document, ". ")
      end)

  The function computes the value at each run from the `:context` given to `Codemode.run/3` (`Codemode.Session` gives the
  agent's input). It must be the same on every attempt of a durable run, whose program hash covers it. `inputs` is a
  read-only global, and an object's keys reach the program sorted.
  """
  alias Codemode.Type

  @enforce_keys [:name, :type, :description, :value]
  defstruct [:name, :type, :description, :value]

  @type t :: %__MODULE__{name: String.t(), type: Type.t(), description: String.t(), value: (term() -> term())}

  @doc "Makes an input. Raises `ArgumentError` if `name` isn't a JavaScript identifier."
  @spec new(String.t(), Type.t(), String.t(), (context :: term() -> term())) :: t()
  def new(name, type, description, value) when is_function(value, 1) do
    if not (name =~ ~r/\A[A-Za-z_$][\w$]*\z/),
      do: raise(ArgumentError, "a program input's name must be a JavaScript identifier, was #{inspect(name)}")

    %__MODULE__{name: name, type: Type.validate!(type), description: description, value: value}
  end

  @doc false
  # The inputs' values as canonical JSON, or `nil` if there are none.
  def values_json([], _context), do: nil
  def values_json(inputs, context), do: Codemode.Json.canonical!(Map.new(inputs, &{&1.name, &1.value.(context)}))
end
