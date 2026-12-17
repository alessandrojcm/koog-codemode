# Supervision is a pluggable adapter; Temporal is one option

The journal (ADR 0001) makes a program run recoverable, but some other process has to notice that a node died and call `agent.run(input, sessionId)` again. We call that the **supervisor** and put it behind an adapter, so durable code mode works in memory with no supervisor and gains one when a deployment needs it. The Temporal adapter runs one workflow per agent session and one heartbeating activity that calls `agent.run(input, sessionId)`. When a node dies, the heartbeat times out and Temporal retries the activity on another node. There, `Persistence` restores the graph and the code-mode node replays the program from the journal. The activity attempt number is the **epoch**, so a zombie node from attempt 3 can't append to the journal once attempt 4 has started. A plain adapter can do the same job with a lease table and a watcher.

## Considered options

- **Temporal stores snapshots, and a `drive` activity runs the interpreter.** Temporal sends an activity to any worker polling the task queue, but tools have to run through the agent's `AIAgentEnvironment`, which exists only in the process running that agent. Supervising the whole agent run avoids the problem, because the tools then run in the same process as the agent.
- **Run psychoscript in workflow code.** Rejected: the interpreter's native threads, JNI and coroutine callbacks break Temporal's rules for workflow code.
- **Activity heartbeat details as the journal.** Rejected: the SDK throttles heartbeats, so the last results before a crash may never reach the server, which breaks write-before-delivery.
