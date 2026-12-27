# Module koog-codemode-temporal

A supervisor that moves an agent session to another machine when the machine running it dies. A supervisor runs a
session and starts a new attempt when one fails. The main library's `LocalSupervisor` can only retry in its own
process. [TemporalSupervisor][dev.alessandrojcm.codemode.temporal.TemporalSupervisor] runs each session on
[Temporal](https://temporal.io), which hands the next attempt to any worker machine that is still alive. With durable
code mode installed, that attempt picks up the program where the dead machine left it.

On every worker machine, register the agents under the same names:

```kotlin
val summing = SupervisedAgent("summing", String.serializer(), String.serializer()) { question, sessionId ->
    buildAgent().use { it.run(question, sessionId) } // a new agent, with installDurableCodeMode, for each attempt
}

val factory = WorkerFactory.newInstance(client)
registerSupervisedAgents(factory.newWorker("agents"), listOf(summing))
factory.start()
```

Then run sessions from any machine:

```kotlin
val answer = TemporalSupervisor(client, taskQueue = "agents").run(summing, sessionId = "order-42", input = question)
```

The [guide](https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin/docs/guide.md#across-machines) shows how the
machines, Temporal and the database fit together.
[examples/durable](https://github.com/alessandrojcm/koog-codemode/tree/main/kotlin/examples/durable) runs a session on two
workers and stops one of them in the middle of a program. The
[module's README](https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin/temporal/README.md) explains how
Temporal's retries map to attempts.

# Package dev.alessandrojcm.codemode.temporal

[TemporalSupervisor][dev.alessandrojcm.codemode.temporal.TemporalSupervisor] runs sessions, and
[registerSupervisedAgents][dev.alessandrojcm.codemode.temporal.registerSupervisedAgents] makes a worker able to run
them. [TemporalSupervisorOptions][dev.alessandrojcm.codemode.temporal.TemporalSupervisorOptions] and
[SessionRetryPolicy][dev.alessandrojcm.codemode.temporal.SessionRetryPolicy] set timeouts and retries.
