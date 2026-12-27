defmodule Codemode.Testing.CheckpointStoreContract do
  @moduledoc """
  The `Codemode.Session.CheckpointStore` contract as tests. Use it in your store's tests, as
  `Codemode.Testing.JournalStoreContract`, and define `new_store/1`, which returns one that holds no sessions.
  """
  alias Codemode.Session.CheckpointStore

  @doc "A store holding no sessions."
  @callback new_store(map()) :: CheckpointStore.t()

  defmacro __using__(_opts) do
    quote location: :keep do
      @behaviour Codemode.Testing.CheckpointStoreContract

      alias Codemode.Session.CheckpointStore
      alias Codemode.FencedOutError

      @messages [%{"role" => "user", "content" => "hi \0"}]

      setup context, do: %{store: new_store(context)}

      describe "checkpoint store contract" do
        test "messages read back as they were saved, and a session without any has none", %{store: store} do
          assert {:ok, nil} = CheckpointStore.claim(store, "s", 1)
          assert :ok = CheckpointStore.save(store, "s", 1, @messages)
          assert {:ok, @messages} = CheckpointStore.claim(store, "s", 1)
          longer = @messages ++ [%{"role" => "assistant", "content" => "hello"}]
          assert :ok = CheckpointStore.save(store, "s", 1, longer)
          assert {:ok, ^longer} = CheckpointStore.claim(store, "s", 1)
        end

        test "a session must be claimed before it is saved", %{store: store} do
          assert {:error, %FencedOutError{}} = CheckpointStore.save(store, "s", 1, @messages)
          assert {:ok, nil} = CheckpointStore.claim(store, "s", 1)
        end

        test "a later attempt gets the messages and fences out an earlier one", %{store: store} do
          {:ok, nil} = CheckpointStore.claim(store, "s", 1)
          :ok = CheckpointStore.save(store, "s", 1, @messages)
          assert {:ok, @messages} = CheckpointStore.claim(store, "s", 2)
          assert {:error, %FencedOutError{}} = CheckpointStore.save(store, "s", 1, [])
          assert {:error, %FencedOutError{}} = CheckpointStore.claim(store, "s", 1)
          assert {:ok, @messages} = CheckpointStore.claim(store, "s", 2)
        end

        test "attempts that all have epoch 0 share the session", %{store: store} do
          {:ok, nil} = CheckpointStore.claim(store, "s", 0)
          assert :ok = CheckpointStore.save(store, "s", 0, @messages)
          assert {:ok, @messages} = CheckpointStore.claim(store, "s", 0)
          assert :ok = CheckpointStore.save(store, "s", 0, @messages)
        end

        test "a deleted session starts over, and others stay", %{store: store} do
          for session <- ["s", "other"] do
            {:ok, nil} = CheckpointStore.claim(store, session, 2)
            :ok = CheckpointStore.save(store, session, 2, @messages)
          end

          assert :ok = CheckpointStore.delete(store, "s")
          assert :ok = CheckpointStore.delete(store, "missing")
          assert {:ok, nil} = CheckpointStore.claim(store, "s", 1)
          assert {:ok, @messages} = CheckpointStore.claim(store, "other", 2)
        end
      end
    end
  end
end
