defmodule Codemode do
  @moduledoc """
  Code mode: the LLM writes one JavaScript program that calls your tools, instead of making a round trip per tool call.

      plus = Codemode.Tool.new("plus", "Adds two numbers.",
        params: [a: :number, b: :number], result: :number,
        run: fn %{"a" => a, "b" => b} -> a + b end)

      code_mode = Codemode.new([plus])
      Codemode.definition(code_mode)  # what to give the LLM: name, description and parameters
      {:ok, result} = Codemode.run(code_mode, "return tools.plus({ a: 1, b: await tools.plus({ a: 2, b: 3 }) })")
      Codemode.Result.render(result)  # "6", what to send back

  A `Codemode` struct is one code-mode tool. An agent may have several, each with its own name and tools, so that some
  programs may only read. `Codemode.Session` is a loop around it; any other works too.

  Programs run in psychoscript, a confined interpreter with no file system, network, processes or timers, in an OS
  thread of their own rather than on a scheduler. `Codemode.Limits` bound them; by default only a 10-second timeout,
  time waiting for tools included. They do use the node's cores: when programs compute on all of them, the schedulers
  have to share, so bound how many run at once on a node that must stay responsive.
  """
  alias Codemode.{Description, Durable, Input, Limits, ProgramCall, Result, Run, SetupError, Telemetry, Tool}
  alias Codemode.Durable.{JournaledRun, ProgramHash, Report, Runs}
  alias Codemode.Supervision.Attempt

  @default_name "run_code"

  @enforce_keys [:name, :description, :tools, :limits, :inputs]
  defstruct [:name, :description, :tools, :limits, :inputs]

  @type t :: %__MODULE__{
          name: String.t(),
          description: String.t(),
          tools: [Tool.t()],
          limits: Limits.t(),
          inputs: [Input.t()]
        }

  @doc """
  A code-mode tool whose programs call `tools`. Options: `:name` (`#{inspect(@default_name)}`), `:limits` (see
  `Codemode.Limits`) and `:inputs`, a list of `Codemode.Input`.
  """
  @spec new([Tool.t()], keyword()) :: t()
  def new(tools, opts \\ []) do
    opts = Keyword.validate!(opts, name: @default_name, limits: [], inputs: [])
    require_distinct!([opts[:name] | Enum.map(tools, & &1.name)], "tools, itself included,")
    require_distinct!(Enum.map(opts[:inputs], & &1.name), "inputs")

    %__MODULE__{
      name: opts[:name],
      description: Description.render(tools, opts[:inputs]),
      tools: tools,
      limits: Limits.new(opts[:limits]),
      inputs: opts[:inputs]
    }
  end

  defp require_distinct!(names, what) do
    case Enum.uniq(names -- Enum.uniq(names)) do
      [] ->
        :ok

      repeated ->
        raise ArgumentError, "a code-mode tool's #{what} must have distinct names; repeated: #{inspect(repeated)}"
    end
  end

  @doc "The code-mode tool as an LLM API wants it: its name, description and parameters as JSON Schema."
  @spec definition(t()) :: %{name: String.t(), description: String.t(), parameters: map()}
  def definition(%__MODULE__{} = code_mode) do
    code = %Codemode.Type.Field{name: "code", type: :string, description: "The JavaScript program to run."}

    %{
      name: code_mode.name,
      description: code_mode.description,
      parameters: Codemode.Type.object_schema([code])
    }
  end

  @doc """
  Runs program `code` and returns how it ended: `{:ok, result}`. A program that failed is a result too, for the LLM to
  read. `{:error, exception}` is what the LLM must not read: a run that couldn't go on, such as a durable one whose
  journal can't be written.

  Each tool call runs in a process of its own, with this process's Logger metadata, `$callers` and OpenTelemetry
  context. They end when the program does, awaited or not, and all of it ends if this process dies.

  Options:

  - `:session_id` and `:call_id`: the conversation, and the LLM's id of this tool call, which name the run. Without them
    it gets a random id.
  - `:durable`: a `Codemode.Durable`, which makes the run durable. It then needs both ids.
  - `:attempt`: the `Codemode.Supervision.Attempt` a supervisor gave the caller, for its session id and epoch.
  - `:context`: what `Codemode.Input` functions get.
  """
  @spec run(t(), String.t(), keyword()) :: {:ok, Result.t()} | {:error, Exception.t()}
  def run(%__MODULE__{} = code_mode, code, opts \\ []) do
    opts = Keyword.validate!(opts, [:session_id, :call_id, :durable, :attempt, :context])
    session_id = opts[:session_id] || (opts[:attempt] && opts[:attempt].session_id)
    call_id = opts[:call_id]
    metadata = %{tool: code_mode.name, code: code, session_id: session_id, call_id: call_id}

    Telemetry.program(metadata, fn ->
      program = %Run{
        code: Codemode.Json.well_formed(code),
        tools: code_mode.tools,
        limits: code_mode.limits,
        inputs_json: Input.values_json(code_mode.inputs, opts[:context]),
        origin: %ProgramCall{
          run_id: run_id(session_id, call_id),
          call_key: nil,
          code_mode_tool: code_mode.name,
          code_mode_call_id: call_id
        },
        key_prefix: nil
      }

      case opts[:durable] do
        nil -> run_once(program)
        durable -> run_durably(program, durable, session_id, opts[:attempt])
      end
    end)
  end

  @doc "As `run/3`, but returns the result itself, and raises the exception of a run that couldn't go on."
  @spec run!(t(), String.t(), keyword()) :: Result.t()
  def run!(%__MODULE__{} = code_mode, code, opts \\ []) do
    case run(code_mode, code, opts) do
      {:ok, result} -> result
      {:error, error} -> raise error
    end
  end

  defp run_id(session_id, call_id) when is_binary(session_id) and is_binary(call_id),
    do: Runs.run_id(session_id, call_id)

  defp run_id(_session_id, _call_id), do: Base.encode16(:crypto.strong_rand_bytes(16), case: :lower)

  # Outside durable mode each execution draws a generation, so that no call key repeats even if a run id does.
  defp run_once(program) do
    generation = Base.encode16(:crypto.strong_rand_bytes(8), case: :lower)
    Run.execute(%{program | key_prefix: "#{program.origin.run_id}:#{generation}"}).result
  end

  defp run_durably(program, %Durable{} = durable, session_id, attempt) do
    if session_id == nil or program.origin.code_mode_call_id == nil do
      message =
        "a durable run needs :session_id and :call_id, the LLM's id of the #{program.origin.code_mode_tool} call: " <>
          "without them it would have no stable run id"

      {:error, %SetupError{message: message}}
    else
      {result, report} = execute_durably(program, durable, attempt)
      Telemetry.durable(report)
      result
    end
  end

  defp execute_durably(program, durable, attempt) do
    run_id = program.origin.run_id
    epoch = attempt && match?(%Attempt{}, attempt) && attempt.epoch
    hash = ProgramHash.compute(program.code, program.tools, program.inputs_json)

    case JournaledRun.claim(durable, run_id, epoch || nil, hash, program.origin.code_mode_tool) do
      {:running, journaled} ->
        program = %{program | journaled: journaled, key_prefix: JournaledRun.key_prefix(journaled)}
        outcome = Run.execute(program)
        {outcome.result, report(run_id, outcome)}

      {:finished, result, epoch} ->
        {{:ok, result}, %Report{run_id: run_id, epoch: epoch, returned_recorded_result: true}}

      {:error, error} ->
        {{:error, error}, %Report{run_id: run_id, failure: error}}
    end
  end

  defp report(run_id, %{journaled: journaled} = outcome) do
    %Report{
      run_id: run_id,
      epoch: journaled.epoch,
      resumed_from_snapshot: with({:snapshot, delivered} <- outcome.started_from, do: delivered) |> integer_or_nil(),
      replayed_calls: journaled.replayed,
      live_calls: journaled.live,
      unjournaled_calls: journaled.started - journaled.live,
      failure: with({:ok, _result} <- outcome.result, do: nil) |> error_or_nil()
    }
  end

  defp integer_or_nil(value), do: if(is_integer(value), do: value)
  defp error_or_nil({:error, error}), do: error
  defp error_or_nil(nil), do: nil
end
