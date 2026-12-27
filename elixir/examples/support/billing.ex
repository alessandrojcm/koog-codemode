defmodule Codemode.Examples.Billing do
  @moduledoc """
  What the billing examples share: five invoices, an LLM that follows a script instead of answering over a network, and
  the printing.
  """
  alias Codemode.Agent, as: CodeAgent
  alias Codemode.Durable.SnapshotStore
  alias Codemode.Durable.SnapshotStore.Snapshot
  alias Codemode.Supervision.SupervisedAgent
  alias Codemode.Testing.ScriptedLLM
  alias Codemode.Tool

  @invoices [{"ada", 1200}, {"grace", 800}, {"alan", 1500}, {"edsger", 300}, {"barbara", 950}]

  @system "You bill customers. Do all of the work in a single program for the run_code tool: charge each invoice once, " <>
            "one after another, and return the receipt ids. Then answer with the receipt ids."

  @program """
  const invoices = [["ada", 1200], ["grace", 800], ["alan", 1500], ["edsger", 300], ["barbara", 950]]
  const receipts = []
  for (const [customer, cents] of invoices) {
    receipts.push(await tools.charge({ customer, cents }))
  }
  return receipts
  """

  def invoices, do: @invoices

  def request do
    "Charge these invoices (amounts in cents): " <>
      Enum.map_join(@invoices, ", ", fn {customer, cents} -> "#{customer} #{cents}" end)
  end

  @doc "The charge the examples die in: the customer is charged, and the program doesn't know."
  def crash_at_charge, do: 4

  @doc "The `charge` tool: `charge` gets the customer, the cents and the program's call, and returns the receipt id."
  def charge_tool(charge) do
    Tool.new("charge", "Charges a customer and returns the receipt id.",
      params: [
        customer: {:string, description: "The customer to charge."},
        cents: {:integer, description: "The amount, in cents."}
      ],
      result: :string,
      run: fn %{"customer" => customer, "cents" => cents}, call -> charge.(customer, cents, call) end
    )
  end

  @doc "The durable agent: its LLM writes the program, then answers with the receipts it returned."
  def agent(charge_tool, journal, snapshots, checkpoints) do
    # Small, so that a five-call program takes a snapshot before it dies. The default is 32.
    durable = Codemode.Durable.new(journal: journal, snapshots: snapshots, snapshot_every: 2)
    chat = ScriptedLLM.chat([{:program, @program}, &answer/1])
    CodeAgent.new(Codemode.new([charge_tool]), chat: chat, system: @system, durable: durable, checkpoints: checkpoints)
  end

  defp answer(request) do
    receipts = request.messages |> List.last() |> Map.fetch!("content") |> JSON.decode!()
    "Charged #{length(receipts)} invoices: #{Enum.join(receipts, ", ")}."
  end

  @doc "`agent` for a supervisor. `on_attempt` runs first, in the attempt's process."
  def supervised(agent, on_attempt \\ fn _attempt -> :ok end) do
    %SupervisedAgent{
      name: "billing",
      run: fn request, attempt ->
        on_attempt.(attempt)
        {:ok, answer} = CodeAgent.run(agent, request, attempt)
        answer
      end
    }
  end

  @doc """
  Waits until the run has a snapshot, which is saved in the background, to show a recovery from it every time. A real
  crash doesn't wait: it may lose the latest snapshot, and the recovery then replays more of the journal, to the same end.
  """
  def await_snapshot(store, run_id, tries \\ 500)
  def await_snapshot(_store, _run_id, 0), do: IO.puts("  no snapshot was stored in time")

  def await_snapshot(store, run_id, tries) do
    case SnapshotStore.latest(store, run_id, Snapshot.current_build()) do
      {:ok, %Snapshot{delivered: delivered}} ->
        IO.puts("  snapshot stored after #{delivered} results")

      _none ->
        Process.sleep(10)
        await_snapshot(store, run_id, tries - 1)
    end
  end

  @doc "Prints what each execution of a durable run did."
  def print_reports, do: :telemetry.attach(__MODULE__, [:codemode, :durable, :stop], &__MODULE__.print_report/4, nil)

  @doc false
  def print_report(_event, _measurements, %{report: report}, _config) do
    resumed =
      if report.resumed_from_snapshot,
        do: "resumed from the snapshot after #{report.resumed_from_snapshot} results; ",
        else: ""

    recorded = if report.returned_recorded_result, do: "; returned the recorded output", else: ""

    IO.puts(
      "  program run #{report.run_id}, epoch #{report.epoch}: #{resumed}replayed #{report.replayed_calls} from the " <>
        "journal, ran #{report.live_calls} live#{recorded}"
    )
  end
end
