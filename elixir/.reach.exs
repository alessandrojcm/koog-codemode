# Reach architecture policy, https://hexdocs.pm/reach: `mix reach.check --arch`, part of `mix precommit` and
# `mise run elixir:check`. There is no baseline: every finding fails.
[
  layers: [
    session: ["Codemode.Session", "Codemode.Session.*"],
    supervision: ["Codemode.Supervision", "Codemode.Supervision.*"],
    durable: ["Codemode.Durable", "Codemode.Durable.*"]
  ],
  deps: [
    forbidden: [
      # The session loop is one user of code mode, not part of it: nothing below may need it.
      {:durable, :session},
      {:supervision, :session},
      # Journals know nothing of who runs an attempt; they get its epoch.
      {:durable, :supervision},
      # A supervisor retries what fails, durable or not. It shares only the database setup.
      {:supervision, :durable, except_edges: [{"Codemode.Supervision.Cluster", "Codemode.Durable.Postgres"}]}
    ]
  ],
  calls: [
    forbidden: [
      # Only a run's process may drive the native run: it owns the messages and the journal's order.
      {"Codemode.*", ["Codemode.Native.start", "Codemode.Native.reply", "Codemode.Native.abort"],
       except: ["Codemode.Run"]},
      # PostgreSQL is optional, and only these modules are left out without it.
      {["Codemode", "Codemode.*"], ["Postgrex.*"],
       except: [
         "Codemode.Durable.Postgres",
         "Codemode.Durable.Postgres*",
         "Codemode.Session.PostgresCheckpointStore",
         "Codemode.Supervision.Cluster"
       ]},
      # So is OpenTelemetry. Context.capture/0 checks for it before it calls.
      {["Codemode", "Codemode.*"], ["OpenTelemetry.*"], except: ["Codemode.OpenTelemetry", "Codemode.Context"]},
      # A library has no configuration, tasks or output of its own.
      {["Codemode", "Codemode.*"], ["Application.get_env", "Application.fetch_env!", "IO.puts"]}
    ]
  ],
  checks: [
    source_paths: ["lib"]
  ]
]
