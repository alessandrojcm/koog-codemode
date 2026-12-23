defmodule Codemode.Json do
  @moduledoc false
  # JSON that keeps the order of an object's keys, which Elixir maps don't: a program's value is shown to the LLM and
  # journaled as the program wrote it, and a program's inputs must reach it in the same order on every node.

  @typedoc "Decoded JSON, an object being `{:object, [{key, value}]}` in the order it was written."
  @type ordered :: nil | boolean() | number() | String.t() | [ordered()] | {:object, [{String.t(), ordered()}]}

  @doc "Decodes `text`, keeping the order of objects' keys. Raises if it isn't JSON."
  @spec decode_ordered!(String.t()) :: ordered()
  def decode_ordered!(text) do
    decoders = %{
      null: nil,
      object_start: fn _outer -> [] end,
      object_push: fn key, value, fields -> [{key, value} | fields] end,
      object_finish: fn fields, outer -> {{:object, Enum.reverse(fields)}, outer} end
    }

    {value, :ok, rest} = :json.decode(text, :ok, decoders)
    if String.trim(rest) != "", do: raise(ArgumentError, "text after the JSON value: #{inspect(rest)}")
    value
  end

  @doc "Encodes decoded JSON: objects in their own order, and maps with their keys sorted."
  @spec encode_ordered!(ordered() | map()) :: String.t()
  def encode_ordered!(value), do: value |> :json.encode(&encode/2) |> IO.iodata_to_binary()

  defp encode({:object, fields}, encoder), do: :json.encode_key_value_list(fields, encoder)
  defp encode(nil, _encoder), do: "null"

  defp encode(map, encoder) when is_map(map),
    do: map |> Enum.sort_by(&elem(&1, 0)) |> :json.encode_key_value_list(encoder)

  defp encode(value, encoder), do: :json.encode_value(value, encoder)

  @doc "Any term the `JSON` module encodes, as JSON with every object's keys sorted: the same text on every node."
  @spec canonical!(term()) :: String.t()
  def canonical!(term), do: term |> JSON.encode!() |> JSON.decode!() |> encode_ordered!()

  @doc "`text` if it is JSON, or else `text` as a JSON string: a journal written by hand may hold anything."
  @spec json_or_string(String.t()) :: String.t()
  def json_or_string(text) do
    case JSON.decode(text) do
      {:ok, _value} -> text
      {:error, _reason} -> JSON.encode!(text)
    end
  end

  @doc "`text` with each byte that isn't UTF-8 replaced by U+FFFD: the native library takes only UTF-8."
  @spec well_formed(String.t()) :: String.t()
  def well_formed(text), do: String.replace_invalid(text)
end
