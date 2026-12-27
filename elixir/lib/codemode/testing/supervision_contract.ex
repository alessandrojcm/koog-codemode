defmodule Codemode.Testing.SupervisionContract do
  @moduledoc """
  The `Codemode.Supervision` contract as tests, in runs where no node dies. Use it in your supervisor's tests, as
  `Codemode.Testing.JournalStoreContract`, and define `start_supervisor/2`, which starts one able to run `agents` with at
  most `max_attempts` attempts and returns `{module, supervisor}`.
  """
  alias Codemode.Supervision.SupervisedAgent

  @doc "Starts a supervisor and returns its module and what the module's functions take."
  @callback start_supervisor(agents :: [SupervisedAgent.t()], max_attempts :: pos_integer()) :: {module(), term()}

  @doc false
  # An agent that tells the test process about each attempt before and after it runs `body`.
  def probe(body) do
    test = self()

    %SupervisedAgent{
      name: "contract",
      run: fn input, attempt ->
        send(test, {:started, attempt, self()})

        try do
          body.(input, attempt)
        after
          send(test, {:ended, attempt})
        end
      end
    }
  end

  @doc false
  # The attempts of `session_id` that the test process was told of so far.
  def attempts(session_id, attempts \\ [], running \\ 0) do
    receive do
      {:started, %{session_id: ^session_id} = attempt, _pid} ->
        if running > 0, do: raise("attempts of #{session_id} overlapped")
        attempts(session_id, [attempt | attempts], running + 1)

      {:ended, %{session_id: ^session_id}} ->
        attempts(session_id, attempts, running - 1)
    after
      0 -> Enum.reverse(attempts)
    end
  end

  @doc false
  # Epochs are all `nil`, or positive and increasing.
  def valid_epochs?(attempts) do
    epochs = Enum.map(attempts, & &1.epoch)
    Enum.all?(epochs, &is_nil/1) or (Enum.all?(epochs, &(&1 > 0)) and epochs == epochs |> Enum.uniq() |> Enum.sort())
  end

  defmacro __using__(_opts) do
    quote location: :keep do
      @behaviour Codemode.Testing.SupervisionContract

      import Codemode.Testing.SupervisionContract, only: [attempts: 1, probe: 1, valid_epochs?: 1]

      alias Codemode.Supervision.SessionFailedError

      describe "supervision contract" do
        test "a session runs once, and completed gives its output without running" do
          agent = probe(fn input, _attempt -> %{"said" => String.upcase(input)} end)
          {module, supervisor} = start_supervisor([agent], 3)
          assert {:ok, %{"said" => "HELLO"}} = module.run(supervisor, agent, "complete", "hello", 5_000)
          assert {:ok, %{"said" => "HELLO"}} = module.run(supervisor, agent, "complete", "other", 5_000)
          assert [%{number: 1}] = attempts("complete")
        end

        test "a failed attempt is followed by another, however it failed" do
          agent =
            probe(fn input, attempt ->
              case attempt.number do
                1 -> raise "again"
                2 -> Process.exit(self(), :kill)
                3 -> self()
                4 -> input
              end
            end)

          {module, supervisor} = start_supervisor([agent], 4)
          assert {:ok, "hello"} = module.run(supervisor, agent, "retried", "hello", 10_000)
          assert_receive {:started, %{number: 1} = first, _}
          assert_receive {:started, %{number: 2} = second, _}
          assert_receive {:started, %{number: 3} = third, _}
          assert_receive {:started, %{number: 4} = fourth, _}
          assert valid_epochs?([first, second, third, fourth])
        end

        test "callers of a running session attach to it, and one that dies leaves it running" do
          agent = probe(fn input, _attempt -> receive(do: (:go -> String.upcase(input))) end)
          {module, supervisor} = start_supervisor([agent], 3)
          first = spawn(fn -> module.run(supervisor, agent, "shared", "hello", 5_000) end)
          assert_receive {:started, _attempt, session}, 5_000
          Process.exit(first, :kill)
          assert {:error, :timeout} = module.run(supervisor, agent, "shared", "ignored", 50)
          others = for _ <- 1..4, do: Task.async(fn -> module.run(supervisor, agent, "shared", "ignored", 5_000) end)
          Process.sleep(50)
          send(session, :go)
          assert Enum.uniq(Task.await_many(others)) == [{:ok, "HELLO"}]
          assert attempts("shared") == []
        end

        test "what another attempt can't mend ends the session after one" do
          errors = %{
            "fenced" => %Codemode.FencedOutError{run_id: "r", epoch: 1, reason: "later"},
            "mismatch" => %Codemode.ProgramMismatchError{run_id: "r"},
            "diverged" => %Codemode.ReplayDivergedError{run_id: "r", call_index: 0, detail: "other"},
            "setup" => %Codemode.SetupError{message: "wrong"}
          }

          agent = probe(fn _input, attempt -> raise errors[attempt.session_id] end)
          {module, supervisor} = start_supervisor([agent], 3)

          for {session_id, error} <- errors do
            assert {:error, %SessionFailedError{attempts: 1, session_id: ^session_id} = failed} =
                     module.run(supervisor, agent, session_id, "x", 5_000)

            assert Exception.message(failed) =~ Exception.message(error)
            assert [%{number: 1}] = attempts(session_id)
          end
        end

        test "a session out of attempts fails, and so does a later run of it" do
          agent = probe(fn _input, _attempt -> raise "retry me" end)
          {module, supervisor} = start_supervisor([agent], 2)
          assert {:error, %SessionFailedError{attempts: 2} = failed} = module.run(supervisor, agent, "out", "x", 5_000)
          assert Exception.message(failed) =~ "retry me"
          assert [%{number: 1}, %{number: 2}] = attempts("out")
          assert {:error, %SessionFailedError{}} = module.run(supervisor, agent, "out", "x", 5_000)
          assert Enum.all?(attempts("out"), &(&1.number > 2))
        end

        test "different sessions run at the same time" do
          test = self()
          agent = probe(fn input, _attempt -> receive(do: (:go -> input)) end)
          {module, supervisor} = start_supervisor([agent], 1)
          runs = for id <- ["a", "b"], do: Task.async(fn -> module.run(supervisor, agent, id, id, 5_000) end)
          assert_receive {:started, _, one}, 5_000
          assert_receive {:started, _, two}, 5_000
          send(one, :go)
          send(two, :go)
          assert Task.await_many(runs) == [{:ok, "a"}, {:ok, "b"}]
        end

        test "a session belongs to one agent" do
          agent = probe(fn input, _attempt -> input end)
          {module, supervisor} = start_supervisor([agent], 1)
          assert {:ok, "x"} = module.run(supervisor, agent, "mine", "x", 5_000)
          assert {:error, %ArgumentError{}} = module.run(supervisor, %{agent | name: "other"}, "mine", "x", 5_000)
        end
      end
    end
  end
end
