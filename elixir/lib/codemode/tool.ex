defmodule Codemode.Tool do
  @moduledoc """
  A tool programs call as `tools.<name>({...})`:

      Codemode.Tool.new("plus", "Adds two numbers.",
        params: [a: {:number, description: "First addend."}, b: {:number, description: "Second addend."}],
        result: :number,
        run: fn %{"a" => a, "b" => b} -> a + b end
      )

  `:run` gets the arguments as decoded JSON, so with string keys, and may take a `Codemode.ProgramCall` second: where
  the call came from, with the call key to dedupe side effects on. It returns anything the `JSON` module encodes. If it
  raises, throws or exits, the program sees a thrown `Error` with the exception's message.

  Arguments that don't match `:params` (see `Codemode.Type`) never reach `:run`: the program gets an `Error` that says
  how they differ from the signature. `:result` is only described to the LLM, not checked.
  """
  alias Codemode.{ProgramCall, Type}

  @enforce_keys [:name, :description, :params, :result, :run]
  defstruct [:name, :description, :params, :result, :run]

  @type t :: %__MODULE__{
          name: String.t(),
          description: String.t(),
          params: [Type.Field.t()],
          result: Type.t(),
          run: (map() -> term()) | (map(), ProgramCall.t() -> term())
        }

  @doc "Makes a tool. `:run` is required; `:params` are none and `:result` is `:unknown` unless given."
  @spec new(String.t(), String.t(), keyword()) :: t()
  def new(name, description, opts) do
    opts = Keyword.validate!(opts, [:run, params: [], result: :unknown])
    run = opts[:run]

    if not (is_function(run, 1) or is_function(run, 2)),
      do: raise(ArgumentError, "tool #{name} needs a :run function of one or two arguments")

    %__MODULE__{
      name: name,
      description: description,
      params: Type.fields(opts[:params]),
      result: Type.validate!(opts[:result]),
      run: run
    }
  end

  @doc "The tool as an LLM API wants it: its name, description and parameters as JSON Schema."
  @spec definition(t()) :: %{name: String.t(), description: String.t(), parameters: map()}
  def definition(%__MODULE__{} = tool) do
    %{name: tool.name, description: tool.description, parameters: Type.object_schema(tool.params)}
  end

  @doc "`tools.<name>({ <arguments> })`, how a program calls the tool."
  @spec signature(t()) :: String.t()
  def signature(%__MODULE__{params: []} = tool), do: "tools.#{tool.name}()"

  def signature(%__MODULE__{} = tool) do
    {optional, required} = Enum.split_with(tool.params, & &1.optional)
    "tools.#{tool.name}({ #{Enum.map_join(required ++ optional, ", ", &Type.field_typescript/1)} })"
  end

  @doc """
  Runs the tool with `args`, decoded JSON, in the calling process. Every way it can fail is an answer:
  `{:error, message}`, `message` being what the program sees thrown.
  """
  @spec call(t(), map(), ProgramCall.t()) :: {:ok, json :: String.t()} | {:error, String.t()}
  def call(%__MODULE__{} = tool, args, %ProgramCall{} = origin) do
    case argument_error(tool, args) do
      nil -> run(tool, args, origin)
      message -> {:error, message}
    end
  end

  defp run(tool, args, origin) do
    result = if is_function(tool.run, 2), do: tool.run.(args, origin), else: tool.run.(args)
    {:ok, JSON.encode!(result)}
  rescue
    error -> {:error, error |> Exception.message() |> Codemode.Json.well_formed()}
  catch
    kind, reason -> {:error, Codemode.Json.well_formed("#{kind}: #{inspect(reason)}")}
  end

  @doc "How `args` don't match the tool's signature, in the signature's terms; `nil` if they do."
  @spec argument_error(t(), map()) :: String.t() | nil
  def argument_error(%__MODULE__{} = tool, args) do
    problems =
      Type.field_mismatches(tool.params, args, "") ++
        for name <- Type.unknown(tool.params, args), do: ~s("#{name}" is not an argument)

    if problems != [] do
      "#{signature(tool)} was called with arguments that don't match its signature: #{Enum.join(problems, "; ")}."
    end
  end
end
