defmodule Codemode.Durable.IdempotencyStore do
  @moduledoc """
  Where a tool with side effects records each call's result by its call key, so that a call made again gets the first
  one's result instead of applying the effect again. Use it through `once!/3`:

      Codemode.Tool.new("charge", "Charges an invoice.",
        params: [invoice: :integer],
        run: fn %{"invoice" => invoice}, call ->
          IdempotencyStore.once!(store, call.call_key, fn -> Billing.charge(invoice) end)
        end
      )

  Applying an effect and recording it are two steps: a crash between them applies it again on recovery. Closing that
  window needs both in one transaction, which only the tool's own storage can give. A deployment whose sessions move
  between nodes needs a store every node shares.
  """
  @type t :: struct()
  @type error :: {:error, Exception.t()}

  @doc "The result recorded for `key` as JSON, or `nil`."
  @callback get(t(), key :: String.t()) :: {:ok, String.t() | nil} | error()

  @doc "Records `json` for `key` unless it has a result, and returns the one it has then."
  @callback put_if_absent(t(), key :: String.t(), json :: String.t()) :: {:ok, String.t()} | error()

  @doc """
  `{:ok, result}` with the result recorded for `call_key`, or else `effect`'s, recorded. It comes back as decoded JSON,
  the first time too, so that every attempt sees the same. `{:error, exception}` is the store's.

  An `effect` that raises records nothing and is run again by a recovery, so raise only when no effect took place; a
  failure the program should see again is a result, such as `%{ok: false}`.
  """
  @spec once(t(), String.t(), (-> term())) :: {:ok, term()} | error()
  def once(%store{} = s, call_key, effect) do
    case store.get(s, call_key) do
      {:ok, nil} -> s |> store.put_if_absent(call_key, JSON.encode!(effect.())) |> decode()
      recorded -> decode(recorded)
    end
  end

  defp decode({:ok, json}), do: {:ok, JSON.decode!(json)}
  defp decode({:error, error}), do: {:error, error}

  @doc "As `once/3`, but returns the result itself, as a tool does, and raises the store's error."
  @spec once!(t(), String.t(), (-> term())) :: term()
  def once!(store, call_key, effect) do
    case once(store, call_key, effect) do
      {:ok, result} -> result
      {:error, error} -> raise error
    end
  end
end

defmodule Codemode.Durable.InMemoryIdempotencyStore do
  @moduledoc """
  A `Codemode.Durable.IdempotencyStore` in a process of this node, which keeps every result for as long as it lives. See
  `Codemode.Durable.InMemoryJournalStore` for how to start it.
  """
  @behaviour Codemode.Durable.IdempotencyStore

  use Agent

  @enforce_keys [:server]
  defstruct [:server]

  @type t :: %__MODULE__{server: GenServer.server()}

  def start_link(opts \\ []), do: Agent.start_link(fn -> %{} end, opts)

  @doc "The store kept by process `server`."
  @spec new(GenServer.server()) :: t()
  def new(server), do: %__MODULE__{server: server}

  @doc "How many call keys have a result."
  @spec size(t()) :: non_neg_integer()
  def size(store), do: Agent.get(store.server, &map_size/1)

  @impl true
  def get(store, key), do: {:ok, Agent.get(store.server, &Map.get(&1, key))}

  @impl true
  def put_if_absent(store, key, json) do
    Agent.get_and_update(store.server, fn results ->
      results = Map.put_new(results, key, json)
      {{:ok, results[key]}, results}
    end)
  end
end
