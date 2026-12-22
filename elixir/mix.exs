defmodule Codemode.MixProject do
  use Mix.Project

  def project do
    [
      app: :codemode,
      version: "0.1.0",
      elixir: "~> 1.20",
      deps: deps(),
      elixirc_options: [warnings_as_errors: true]
    ]
  end

  def application do
    [extra_applications: [:logger], mod: {Codemode.Application, []}]
  end

  defp deps do
    [
      {:rustler, "~> 0.38.0", runtime: false},
      {:postgrex, "~> 0.23"}
    ]
  end
end
