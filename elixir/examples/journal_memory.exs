# Durable code mode in memory: an agent that bills five customers crashes in the fourth charge, after the customer was
# charged and before the program got the receipt, and `Codemode.Supervision.Local` runs it again. Nobody is charged twice.
#
# With `--tool-calling` the LLM calls `charge` itself, without code mode or a journal: the "before". The new attempt
# starts over, and charges four customers again.
defmodule JournalMemory do
  @moduledoc false
  alias Codemode.Agent, as: CodeAgent
  alias Codemode.Agent.InMemoryCheckpointStore
  alias Codemode.Durable.{InMemoryJournalStore, InMemorySnapshotStore}
  alias Codemode.Examples.Billing
  alias Codemode.Supervision.Local
  alias Codemode.Testing.ScriptedLLM

  @session "invoices-2026-12"

  def run(args) do
    tool_calling? = args == ["--tool-calling"]
    # The payment provider, and what must outlive an attempt. In this node's memory they survive a crashed attempt, not
    # the node.
    {:ok, ledger} = Agent.start_link(fn -> %{charges: [], executions: 0, attempt: nil, unkeyed?: tool_calling?} end)
    {:ok, journal} = InMemoryJournalStore.start_link()
    {:ok, snapshots} = InMemorySnapshotStore.start_link()
    {:ok, checkpoints} = InMemoryCheckpointStore.start_link()
    {:ok, sessions} = Local.start_link()

    snapshots = InMemorySnapshotStore.new(snapshots)
    charge = Billing.charge_tool(&charge(ledger, snapshots, &1, &2, &3))

    agent =
      if tool_calling?,
        do: CodeAgent.new(Codemode.new([]), tools: [charge], chat: ScriptedLLM.chat(tool_calls())),
        else:
          Billing.agent(charge, InMemoryJournalStore.new(journal), snapshots, InMemoryCheckpointStore.new(checkpoints))

    billing =
      Billing.supervised(agent, fn attempt ->
        pid = self()
        Agent.update(ledger, &%{&1 | attempt: pid})
        IO.puts("attempt #{attempt.number}")
      end)

    Billing.print_reports()
    IO.puts("#{if tool_calling?, do: "tool calling", else: "durable code mode"}; session #{@session}")
    IO.puts("> #{Billing.request()}")
    {:ok, answer} = Local.run(sessions, billing, @session, Billing.request())
    IO.puts("< #{answer}")
    print_ledger(Agent.get(ledger, & &1.charges))
  end

  # Like a real provider's idempotency keys, the ledger applies one charge per key and answers a key it has seen with the
  # first charge. Without a journal, a call has no key that a retry would repeat: a real LLM, asked again, makes new ids.
  defp charge(ledger, snapshots, customer, cents, call) do
    {receipt, what, key, state} =
      Agent.get_and_update(ledger, fn state ->
        state = update_in(state.executions, &(&1 + 1))
        key = if state.unkeyed?, do: "unkeyed-#{state.executions}", else: call.call_key

        case List.keyfind(state.charges, key, 0) do
          {_key, receipt, _customer} ->
            {{receipt, "already charged, same receipt", key, state}, state}

          nil ->
            receipt = "rcpt-#{length(state.charges) + 1}"
            {{receipt, "charged", key, state}, update_in(state.charges, &[{key, receipt, customer} | &1])}
        end
      end)

    IO.puts("  charge #{customer} #{cents} -> #{receipt} (#{what}; key #{key})")
    if state.executions == Billing.crash_at_charge(), do: crash(state, snapshots, customer, call)
    receipt
  end

  # Kills the attempt's process, which takes its program and this call with it.
  defp crash(state, snapshots, customer, call) do
    if not state.unkeyed?, do: Billing.await_snapshot(snapshots, call.run_id)
    IO.puts("  crash: #{customer} is charged, and the program doesn't know")
    Process.exit(state.attempt, :kill)
    Process.sleep(:infinity)
  end

  defp tool_calls do
    calls =
      for {{customer, cents}, n} <- Enum.with_index(Billing.invoices(), 1) do
        [%{"id" => "call-#{n}", "name" => "charge", "arguments" => %{"customer" => customer, "cents" => cents}}]
      end

    calls ++ ["Charged 5 invoices."]
  end

  defp print_ledger(charges) do
    IO.puts("ledger: #{length(charges)} charges for #{length(Billing.invoices())} invoices")
    times = Enum.frequencies_by(charges, fn {_key, _receipt, customer} -> customer end)

    for {customer, _cents} <- Billing.invoices(), times[customer] != 1 do
      IO.puts("  #{customer} was charged #{times[customer]} times")
    end
  end
end

JournalMemory.run(System.argv())
