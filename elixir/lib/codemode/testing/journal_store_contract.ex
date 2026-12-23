defmodule Codemode.Testing.JournalStoreContract do
  @moduledoc """
  The `Codemode.Durable.JournalStore` contract as tests, for your own store's:

      defmodule MyStoreTest do
        use ExUnit.Case
        use Codemode.Testing.JournalStoreContract

        # Two stores over one backend that holds no journals, as two nodes have them.
        def new_stores(_context), do: {MyStore.new(...), MyStore.new(...)}
      end
  """
  alias Codemode.Durable.Journal
  alias Codemode.Durable.Journal.{Header, RecordedCall}
  alias Codemode.Durable.JournalStore
  alias Codemode.FencedOutError

  @doc "Two stores over one backend, holding no journals."
  @callback new_stores(map()) :: {JournalStore.t(), JournalStore.t()}

  @doc false
  def header(run_id \\ "run-1", overrides \\ []) do
    struct!(
      %Header{
        run_id: run_id,
        program_hash: "hash",
        random_seed: 42,
        started_at_ms: 1_700_000_000_000,
        code_mode_tool: "run_code"
      },
      overrides
    )
  end

  @doc false
  def call(index, overrides \\ []) do
    struct!(
      %RecordedCall{
        call_index: index,
        delivery_index: index,
        tool: "plus",
        args_json: ~s({"a":#{index},"b":1}),
        result: {:ok, "#{index + 1}"}
      },
      overrides
    )
  end

  @doc false
  def epoch(store, run_id \\ "run-1") do
    {:ok, journal} = JournalStore.claim(store, header(run_id))
    journal.epoch
  end

  @doc false
  # What a node does as the owner of a run: record calls after those it holds, then finish, until it is fenced out.
  def own(store, node, %Journal{} = journal) do
    run_id = journal.header.run_id
    held = length(journal.calls)

    recorded =
      Enum.reduce_while(held..(held + 4), 0, fn index, recorded ->
        case JournalStore.record_call(store, run_id, journal.epoch, call(index, tool: node)) do
          :ok -> {:cont, recorded + 1}
          {:error, %FencedOutError{}} -> {:halt, recorded}
        end
      end)

    %{recorded: recorded, finished: JournalStore.complete(store, run_id, journal.epoch, node) == :ok, node: node}
  end

  @doc false
  # Each node claims the run and goes on as its owner, all at once.
  def race(nodes, run_id) do
    nodes
    |> Enum.map(fn {store, node} -> Task.async(fn -> claim_and_own(store, node, run_id) end) end)
    |> Task.await_many()
  end

  defp claim_and_own(store, node, run_id) do
    case JournalStore.claim(store, header(run_id)) do
      {:ok, %{result_json: nil} = journal} -> own(store, node, journal)
      {:ok, _finished} -> %{recorded: 0, finished: false, node: node}
    end
  end

  defmacro __using__(_opts) do
    quote location: :keep do
      @behaviour Codemode.Testing.JournalStoreContract

      import Codemode.Testing.JournalStoreContract,
        only: [header: 0, header: 1, header: 2, call: 1, call: 2, epoch: 1, epoch: 2, own: 3, race: 2]

      alias Codemode.Durable.{Journal, JournalStore}
      alias Codemode.{FencedOutError, JournalError}

      setup context do
        {store, other} = new_stores(context)
        %{store: store, other: other}
      end

      describe "journal store contract" do
        test "the first claim creates the journal at epoch 1", %{store: store} do
          assert {:ok, nil} = JournalStore.read(store, "run-1")
          assert {:ok, journal} = JournalStore.claim(store, header())
          assert journal == %Journal{header: header(), epoch: 1, calls: [], result_json: nil}
          assert {:ok, ^journal} = JournalStore.read(store, "run-1")
        end

        test "a header without a code-mode tool keeps none", %{store: store} do
          header = header("run-1", code_mode_tool: nil)
          assert {:ok, %{header: ^header}} = JournalStore.claim(store, header)
          assert {:ok, %{header: ^header}} = JournalStore.read(store, "run-1")
        end

        test "claiming again raises the epoch and keeps the header and calls", %{store: store} do
          :ok = JournalStore.record_call(store, "run-1", epoch(store), call(0))
          other = header("run-1", random_seed: 7, program_hash: "other", code_mode_tool: "other")
          assert {:ok, journal} = JournalStore.claim(store, other)
          assert journal == %Journal{header: header(), epoch: 2, calls: [call(0)], result_json: nil}
        end

        test "an explicit epoch must be greater than the current one", %{store: store} do
          assert {:error, %FencedOutError{}} = JournalStore.claim(store, header(), 0)
          assert {:error, %FencedOutError{}} = JournalStore.claim(store, header(), -5)
          assert {:ok, nil} = JournalStore.read(store, "run-1")
          assert {:ok, %{epoch: 3}} = JournalStore.claim(store, header(), 3)
          assert {:error, %FencedOutError{}} = JournalStore.claim(store, header(), 3)
          assert {:error, %FencedOutError{}} = JournalStore.claim(store, header(), 2)
          assert {:ok, %{epoch: 3}} = JournalStore.read(store, "run-1")
          assert {:ok, %{epoch: 5}} = JournalStore.claim(store, header(), 5)
        end

        test "calls come back in the order they were recorded, failures and any text included", %{store: store} do
          epoch = epoch(store)

          calls = [
            call(0, call_index: 2),
            call(1, call_index: 0, result: {:error, "bad \0 input ☃"}),
            call(2, call_index: 1, result: {:ok, ~S({"b":1,"a":"\u0000"})})
          ]

          for call <- calls, do: assert(:ok = JournalStore.record_call(store, "run-1", epoch, call))
          assert {:ok, %{calls: ^calls}} = JournalStore.read(store, "run-1")
          assert {:ok, %{calls: ^calls}} = JournalStore.claim(store, header())
        end

        test "a write with an epoch that isn't current is fenced out", %{store: store} do
          stale = epoch(store)
          :ok = JournalStore.record_call(store, "run-1", stale, call(0))
          current = epoch(store)

          for epoch <- [stale, current + 1] do
            assert {:error, %FencedOutError{}} = JournalStore.record_call(store, "run-1", epoch, call(1))
            assert {:error, %FencedOutError{}} = JournalStore.complete(store, "run-1", epoch, "done")
          end

          assert {:ok, %{calls: [_], result_json: nil}} = JournalStore.read(store, "run-1")
          assert :ok = JournalStore.record_call(store, "run-1", current, call(1))
        end

        test "a repeated delivery index or call index is refused", %{store: store} do
          epoch = epoch(store)
          :ok = JournalStore.record_call(store, "run-1", epoch, call(0))
          assert {:error, %JournalError{}} = JournalStore.record_call(store, "run-1", epoch, call(0, call_index: 5))
          assert {:error, %JournalError{}} = JournalStore.record_call(store, "run-1", epoch, call(1, call_index: 0))
          assert :ok = JournalStore.record_call(store, "run-1", epoch, call(1))
          assert {:ok, %{calls: calls}} = JournalStore.read(store, "run-1")
          assert calls == [call(0), call(1)]
        end

        test "writing to a run never claimed fails", %{store: store} do
          assert {:error, %JournalError{}} = JournalStore.record_call(store, "missing", 1, call(0))
          assert {:error, %JournalError{}} = JournalStore.complete(store, "missing", 1, "done")
          assert {:ok, nil} = JournalStore.read(store, "missing")
        end

        test "a finished run keeps its result and takes no more writes", %{store: store} do
          epoch = epoch(store)
          :ok = JournalStore.record_call(store, "run-1", epoch, call(0))
          assert :ok = JournalStore.complete(store, "run-1", epoch, "done \0")
          assert {:error, %FencedOutError{}} = JournalStore.record_call(store, "run-1", epoch, call(1))
          assert {:error, %FencedOutError{}} = JournalStore.complete(store, "run-1", epoch, "again")
          assert {:ok, %{result_json: "done \0", calls: [_], epoch: epoch}} = JournalStore.claim(store, header())
          assert {:error, %FencedOutError{}} = JournalStore.record_call(store, "run-1", epoch, call(1))
        end

        test "run ids are listed by prefix, in which no character is a wildcard", %{store: store} do
          ids = ["s1:a", "s1:b", "s10:a", "a_b", "axb", "a%b", "a*b", "a?b", "a[b]", "a\\b", "a{b}"]
          for id <- ids, do: epoch(store, id)

          list = fn prefix ->
            {:ok, found} = JournalStore.list_run_ids(store, prefix)
            Enum.sort(found)
          end

          assert list.("") == Enum.sort(ids)
          assert list.("s1:") == ["s1:a", "s1:b"]
          assert list.("s1") == ["s10:a", "s1:a", "s1:b"]
          assert list.("s3:") == []
          for id <- ids, do: assert(list.(id) == [id])
        end

        test "delete removes a finished run, which can then start again at epoch 1", %{store: store} do
          assert {:ok, false} = JournalStore.delete(store, "run-1")
          {:ok, %{epoch: 4}} = JournalStore.claim(store, header(), 4)
          :ok = JournalStore.record_call(store, "run-1", 4, call(0))
          assert {:error, %JournalError{}} = JournalStore.delete(store, "run-1")
          :ok = JournalStore.complete(store, "run-1", 4, "done")
          epoch(store, "run-10")

          assert {:ok, true} = JournalStore.delete(store, "run-1")
          assert {:ok, ["run-10"]} = JournalStore.list_run_ids(store, "")
          assert {:error, %JournalError{}} = JournalStore.record_call(store, "run-1", 4, call(1))
          again = header("run-1", random_seed: 7)
          assert {:ok, %{header: ^again, epoch: 1, calls: [], result_json: nil}} = JournalStore.claim(store, again)
          assert :ok = JournalStore.record_call(store, "run-1", 1, call(0))
        end

        test "delete_finished_before keeps unfinished, newer and other sessions' runs", %{store: store} do
          for {id, started, finished} <- [
                {"s:old", 100, true},
                {"s:boundary", 200, true},
                {"s:running", 100, false},
                {"t:old", 100, true}
              ] do
            {:ok, %{epoch: epoch}} = JournalStore.claim(store, header(id, started_at_ms: started))
            :ok = JournalStore.record_call(store, id, epoch, call(0))
            if finished, do: :ok = JournalStore.complete(store, id, epoch, "done")
          end

          assert {:ok, ["s:old"]} = JournalStore.delete_finished_before(store, "s:", 200)
          assert {:ok, deleted} = JournalStore.delete_finished_before(store, "", 201)
          assert Enum.sort(deleted) == ["s:boundary", "t:old"]
          assert {:ok, ["s:running"]} = JournalStore.list_run_ids(store, "")
        end

        test "concurrent claims from two nodes each get an epoch of their own", %{store: store, other: other} do
          epochs =
            1..32
            |> Task.async_stream(fn i -> epoch(if(rem(i, 2) == 0, do: store, else: other)) end, max_concurrency: 32)
            |> Enum.map(fn {:ok, epoch} -> epoch end)

          assert Enum.sort(epochs) == Enum.to_list(1..32)
        end

        test "a stale owner's writes racing a takeover land before it or not at all", %{store: store, other: other} do
          for round <- 1..20 do
            id = "takeover-#{round}"
            {:ok, stale} = JournalStore.claim(store, header(id))
            owner = Task.async(fn -> own(store, "a", stale) end)
            takeover = Task.async(fn -> Process.sleep(rem(round, 4)) && JournalStore.claim(other, header(id)) end)
            owner = Task.await(owner)
            {:ok, taken} = Task.await(takeover)

            assert {:ok, ^taken} = JournalStore.read(other, id)
            assert length(taken.calls) == owner.recorded
            assert taken.result_json == if(owner.finished, do: "a")
          end
        end

        test "two nodes racing over a run leave one owner that finished", %{store: store, other: other} do
          for round <- 1..20 do
            id = "race-#{round}"

            owners = race([{store, "a"}, {other, "b"}], id)
            {:ok, journal} = JournalStore.read(store, id)
            assert [winner] = Enum.filter(owners, & &1.finished)
            assert journal.result_json == winner.node
            assert Enum.map(journal.calls, & &1.delivery_index) == Enum.to_list(0..(length(journal.calls) - 1))
            for owner <- owners, do: assert(Enum.count(journal.calls, &(&1.tool == owner.node)) == owner.recorded)
          end
        end

        test "a delete racing a claim leaves the run gone or started again", %{store: store, other: other} do
          for round <- 1..20 do
            id = "delete-#{round}"
            :ok = JournalStore.complete(store, id, epoch(store, id), "done")
            delete = Task.async(fn -> JournalStore.delete(store, id) end)
            {:ok, claimed} = JournalStore.claim(other, header(id, random_seed: 7))
            assert {:ok, true} = Task.await(delete)
            {:ok, now} = JournalStore.read(other, id)
            assert now == if(claimed.result_json, do: nil, else: claimed)
            assert claimed.epoch == if(claimed.result_json, do: 2, else: 1)
          end
        end
      end
    end
  end
end
