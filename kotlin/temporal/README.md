# koog-codemode-temporal

A Temporal **supervisor** for code-mode agents (ADR 0002). `TemporalSupervisor` runs each agent session as a Temporal
workflow, so when the node running a session dies, another worker takes it over. With Koog's `Persistence` and durable
code mode installed, the new attempt resumes the agent graph and replays any program run in progress from its journal.

## Use

Register the agents on every worker that polls the task queue, under the same names:

```kotlin
val agent = SupervisedAgent("planner", Request.serializer(), Answer.serializer()) { input, sessionId ->
    buildAgent().run(input, sessionId)
}

val factory = WorkerFactory.newInstance(client)
registerSupervisedAgents(factory.newWorker("agents"), listOf(agent))
factory.start()
```

Run sessions from anywhere with a `WorkflowClient`:

```kotlin
val supervisor = TemporalSupervisor(client, taskQueue = "agents")
val answer = supervisor.run(agent, sessionId = "order-42", input = request)
```

`run` for a session that is already running or has finished attaches to it and returns its output, without running the
agent again. Cancelling `run`'s caller stops waiting and leaves the session running.

## How it works

- A session is one workflow, with id `koog-codemode-session:<sessionId>`. It schedules one activity, which runs the
  agent with `Attempt(sessionId, n, epoch = n)` in its coroutine context. `n` is Temporal's activity attempt number,
  and also the **epoch** the session's durable program runs claim their journals with.
- The activity's thread heartbeats while the agent runs in a coroutine. When a node dies, its heartbeats stop and
  Temporal retries the activity on another worker after the heartbeat timeout. When Temporal cancels or times out an
  attempt, or the worker shuts down, the next heartbeat cancels the agent's coroutine.
- Attempt numbers only increase: the workflow schedules exactly one activity, never retries itself or continues as new,
  and a session id is never reused (`REJECT_DUPLICATE`). A session that failed stays failed. Resetting a session's
  workflow from Temporal's UI or CLI would start attempt numbers at 1 again, so it is not supported. The same happens
  once the namespace's retention period has removed a closed session's workflow: running that session id again starts
  at attempt 1, and a journal kept from its earlier attempts fences it out. Rerun a session under a new session id, or
  abandon and delete its runs with `DurableRuns` first (see the library's README, "After a supervisor gives up").
- `FencedOutException`, `ProgramMismatchException` and `ReplayDivergedException` end a session at once, as do the
  exception types in `SessionRetryPolicy.nonRetryableExceptions`. `run` then throws `SupervisedSessionFailedException`.

`TemporalSupervisorOptions` documents the timeouts and retry policy, and their defaults.

## Depend on it

Through a composite build, as for the library (see the [library's README](../README.md#depend-on-it)). With
`includeBuild("../koog-codemode/kotlin")` in your settings, add:

```kotlin
dependencies {
    implementation("dev.alessandrojcm:koog-codemode-temporal:0.1.0")
}
```

The tests run against Temporal's in-process test server: no Docker and no network.
