# Module koog-codemode-opentelemetry

Shows durable program runs in OpenTelemetry traces. When durable code mode recovers a program after a crash, it
answers the calls the journal already holds without running them again, so those calls have no spans of their own.
[ProgramRunSpanAdapter][dev.alessandrojcm.codemode.opentelemetry.ProgramRunSpanAdapter] adds attributes to the
`run_code` span instead. They say whether the run was recovered, how many calls the journal answered, and how many ran
live.

```kotlin
val programRuns = ProgramRunSpanAdapter()
install(OpenTelemetry) { addSpanAdapter(programRuns) }
install(DurableCodeMode) { onProgramRun(programRuns) }
```

The [guide](https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin/docs/guide.md#surviving-a-crash-durable-code-mode)
explains durable code mode.

# Package dev.alessandrojcm.codemode.opentelemetry

[ProgramRunSpanAdapter][dev.alessandrojcm.codemode.opentelemetry.ProgramRunSpanAdapter] puts each program run's report
on its span.
