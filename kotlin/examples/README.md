# Examples

Each folder here is a complete agent that uses code mode. If you haven't read it yet, start with the
[guide](../docs/guide.md), which explains the ideas these examples use.

Every example has tests that use a fake LLM, so they run without a network or an API key. Run Gradle in `kotlin/`, one
directory up:

```sh
mise x -- gradle :examples:calculator:test    # or ./gradlew :examples:calculator:test without mise
```

Most examples can also run against a real LLM through [OpenCode Go](https://opencode.ai/docs/console/go/). Those
commands need an `OPENCODE_KEY`, which `fnox` reads from your keychain (see `fnox.toml` at the repository's root).

Live runs use Hy4 Flash or DeepSeek V4.1 Flash, both paid. To run any of them on a free model instead, set
`OPENCODE_GO_MODEL`:

```sh
OPENCODE_GO_MODEL=subq-savant-1.4-free mise run tone:compare
```

`subq-savant-1.4-free` is free and doesn't train on your requests. Go's other free models only work if your account
allows providers that train on request data.

## Before and after

Every example that talks to an LLM also runs without code mode, with the LLM calling the same tools itself one at a
time, as Koog's original examples do. Its `compare` task runs one task both ways and prints, for each run, whether it
was right, the wall time, the LLM calls, the tool calls and the tokens:

```sh
OPENCODE_GO_MODEL=subq-savant-1.4-free mise run guesser:compare 2    # 2 runs in each mode
```

Averages of 2 runs per mode on `subq-savant-1.4-free`, measured on 2026-12-19. "Correct" is each example's own check,
the same in both modes, and doesn't trust what the agent says it did.

| example | mode | correct | wall s | LLM calls | input tokens | output tokens |
|---|---|---|---|---|---|---|
| calculator | tool calling | 2/2 | 399.8 | 13.0 | 19,977 | 24,469 |
| | code mode | 2/2 | 20.6 | 2.0 | 2,048 | 1,549 |
| tone | tool calling | 2/2 | 118.9 | 3.0 | 6,003 | 7,073 |
| | code mode | 2/2 | 25.3 | 2.0 | 3,487 | 1,824 |
| guesser | tool calling | 2/2 | 11.1 | 8.0 | 6,056 | 398 |
| | code mode | 2/2 | 10.1 | 2.0 | 1,535 | 600 |
| custom-subgraph | tool calling | 2/2 | 57.5 | 8.0 | 23,379 | 4,919 |
| | code mode | 2/2 | 42.6 | 3.0 | 5,053 | 2,276 |
| banking | tool calling | 2/2 | 24.0 | 8.0 | 7,417 | 1,525 |
| | code mode | 2/2 | 58.5 | 6.0 | 5,725 | 3,056 |
| projectgen | tool calling | 2/2 | 93.2 | 20.0 | 119,565 | 4,993 |
| | code mode | 1/2 | 179.0 | 13.5 | 68,463 | 10,760 |
| journal-memory | tool calling | 0/2 | 21.4 | 6.5 | 3,363 | 946 |
| | code mode | 2/2 | 7.5 | 2.0 | 1,245 | 402 |

Code mode wins clearly where a task needs many tool calls that the LLM would otherwise make one round trip at a time
(calculator, tone, custom-subgraph), and on correctness where a run must survive a crash (journal-memory, where the
plain agent's retry charged four customers twice). Where a request needs only a handful of calls (guesser, banking),
code mode still makes fewer LLM calls, but writing the program costs about as much as the round trips it saves.
projectgen is slower in code mode: its programs run Gradle builds, which outlast a program's default 10-second
timeout, so the LLM rewrites them; in the failed run the agent reported a build that the independent check found
broken.

## Basics

### calculator

An agent that does arithmetic with `plus`, `minus`, `multiply` and `divide` tools. It can run with or without code
mode, so you can see the difference. Read this one first. It matches
[Your first code-mode agent](../docs/guide.md#your-first-code-mode-agent).

```sh
mise run calculator --code-mode "(10 + 20) * (5 + 5) / (2 - 11)"
mise run calculator:compare 3    # solves one 40-step problem 3 times in each mode and compares time and cost
```

### tone

An agent that finds the tone of every sentence in a document. Its program calls three tone tools for every sentence
at once. The program gets the sentences from a [program input](../docs/guide.md#inputs), so the LLM never copies the
document.

```sh
mise run tone --code-mode
mise run tone:compare        # the demo document with and without code mode
```

### guesser

An agent that guesses a number you are thinking of, by asking "is it greater than 50?" and so on. The whole binary
search is one program. The tool waits for a person to answer, so the example changes the program's
[limits](../docs/guide.md#limits) to allow for that.

```sh
mise run guesser --console        # you answer the questions
mise run guesser --tool-calling   # the LLM asks each question itself
mise run guesser:compare          # guesses 42 in 1..100 both ways; correct only if 42 was confirmed
```

## Code mode inside a larger graph

### custom-subgraph

A research assistant with three steps: research a topic, plan an outline, and write a summary. Only the research step
uses code mode. Its program runs several web searches at once, and its result goes straight to the planning step,
as in [Using the program's result in your own nodes](../docs/guide.md#using-the-programs-result-in-your-own-nodes).

```sh
mise run custom-subgraph "the history of artificial intelligence"
mise run custom-subgraph:compare   # research step as Koog's tool-calling task subgraph, then in code mode
```

The comparison counts a run correct when the summary uses the research: the Dartmouth workshop, an AI winter, and deep
learning or the Transformer.

### banking

A banking assistant that first decides whether a request is a money transfer or a question about spending, then
sends it to one of two code-mode subgraphs. Each subgraph has its own tools, so the spending subgraph can't send
money. This is the graph drawn in
[Where code mode sits in the agent's graph](../docs/guide.md#where-code-mode-sits-in-the-agents-graph). Transfers use
a [call key](../docs/guide.md#tools-that-must-not-run-twice) so a crash never sends money twice.

```sh
mise run banking "Send 25 euros to Daniel for dinner"
mise run banking:compare   # both demo requests, with the notebook's tools and then in code mode
```

Without code mode, the LLM gets the notebook's own tools (`getTransactions` as text, and `sumArray`), and `sendMoney`
has no call key to dedupe on, as in the notebook. A run is correct if exactly one 25-euro transfer reached Alice and the
answer gives the right restaurant total.

### projectgen

An agent that generates a small software project, checks that it builds, and fixes it if not. Its tools write files
and run commands, and each one is safe to run again after a crash.

```sh
mise run projectgen "a Kotlin hello-world app"
mise run projectgen:compare   # one project each way; correct only if `gradle build` passes in it afterwards
```

Without code mode, the LLM calls the file and command tools itself and nothing makes the run durable, as in Koog's
example, so the tools apply every call. In code mode they still refuse a call without a call key.

## Surviving crashes

These examples use [durable code mode](../docs/guide.md#surviving-a-crash-durable-code-mode).

### journal-memory

A billing agent whose program charges five customers. The example crashes it during the fourth charge, then runs it
again in the same process. The second attempt doesn't charge the first customers again. Everything is kept in memory.

```sh
mise run journal-memory
mise run journal-memory --tool-calling   # plain tool calling: the retry charges the first customers again
mise run journal-memory:compare          # the same crash both ways, live; correct if everyone is charged once
```

### journal-postgres

The same billing agent, kept in PostgreSQL and run as two separate processes. Process A crashes, and process B
finishes the job. Needs Docker.

```sh
mise run journal-postgres:up        # start PostgreSQL in Docker
mise run journal-postgres:node A    # crashes during the fourth charge
mise run journal-postgres:node B    # finishes the job
mise run journal-postgres:down      # stop PostgreSQL and delete its data
```

### durable

An agent running on two worker machines managed by [Temporal](https://temporal.io). Worker A stops in the middle of
a program, and worker B picks it up. This is the setup in [Across machines](../docs/guide.md#across-machines). It runs
entirely in its test, with no Docker:

```sh
mise x -- gradle :examples:durable:test
```

### journal-redis

Shows how to store journals somewhere the library doesn't support yet, here Redis. It also shows how to check your
store with the library's ready-made tests. Needs Docker.

```sh
mise run redis:demo
```

## Shared code

[support](support) isn't an example. It holds the OpenCode Go client and models that the live runs share, and the
`Comparison` that the `compare` tasks print their tables with.
