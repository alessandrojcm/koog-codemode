defmodule Codemode.MixProject do
  use Mix.Project

  @source_url "https://github.com/alessandrojcm/koog-codemode"

  def project do
    [
      app: :codemode,
      version: "0.1.0",
      elixir: "~> 1.20",
      elixirc_paths: elixirc_paths(Mix.env()),
      deps: deps(),
      aliases: aliases(),
      docs: docs()
    ]
  end

  def application, do: [extra_applications: [:logger, :crypto]]

  def cli, do: [preferred_envs: [precommit: :test]]

  defp elixirc_paths(:test), do: ["lib", "examples/support", "test/support"]
  defp elixirc_paths(:dev), do: ["lib", "examples/support"]
  defp elixirc_paths(_), do: ["lib"]

  defp deps do
    [
      {:rustler, "~> 0.38.0", runtime: false},
      {:telemetry, "~> 1.4"},
      # Only for the PostgreSQL stores and `Codemode.Supervision.Cluster`.
      {:postgrex, "~> 0.23.1", optional: true},
      # Only for `Codemode.OpenTelemetry`.
      {:opentelemetry_api, "~> 1.5", optional: true},
      {:opentelemetry, "~> 1.7", only: :test},
      # The live example's HTTP client.
      {:req, "~> 0.7.5", only: :dev},
      # The Redis example's client.
      {:redix, "~> 1.5", only: [:dev, :test]},
      {:credo, "~> 1.7", only: [:dev, :test], runtime: false},
      {:ex_slop, "~> 0.4", only: [:dev, :test], runtime: false},
      # Checks the architecture rules in .reach.exs. In :test too, because `precommit` runs there.
      {:reach, "~> 2.8", only: [:dev, :test], runtime: false},
      {:ex_doc, "~> 0.40", only: :dev, runtime: false}
    ]
  end

  defp aliases do
    [
      precommit: [
        # First: dependencies' own tasks unload the archived Hex tasks from this Mix process.
        "hex.audit",
        "credo",
        "reach.check --arch",
        "compile --warnings-as-errors",
        "deps.unlock --unused",
        "format",
        "test"
      ]
    ]
  end

  defp docs, do: [main: "readme", extras: ["README.md"], source_url: @source_url]
end
