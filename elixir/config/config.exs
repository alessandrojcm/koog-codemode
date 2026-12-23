import Config

# Only this repository's own tests and tools: a library's configuration doesn't reach the applications that use it.

# A key CodemodeTest sets, to see that tools get their caller's metadata.
config :logger, :default_formatter, metadata: [:request]

if config_env() == :test do
  # Codemode.OpenTelemetryTest sets its own exporter.
  config :opentelemetry, span_processor: :simple, traces_exporter: :none
end
