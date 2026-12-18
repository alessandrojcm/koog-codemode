# Examples

Each folder here is a complete agent that uses code mode. If you haven't read it yet, start with the
[guide](../docs/guide.md), which explains the ideas these examples use.

Every example has tests that use a fake LLM, so they run without a network or an API key:

```sh
mise x -- gradle :examples:calculator:test    # or ./gradlew :examples:calculator:test without mise
```

Most examples can also run against a real LLM through [OpenCode Go](https://opencode.ai/docs/console/go/). Those
commands need an `OPENCODE_KEY`, which `fnox` reads from your keychain (see `fnox.toml`).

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
```

### guesser

An agent that guesses a number you are thinking of, by asking "is it greater than 50?" and so on. The whole binary
search is one program. The tool waits for a person to answer, so the example changes the program's
[limits](../docs/guide.md#limits) to allow for that.

```sh
mise run guesser --console    # you answer the questions
```

## Code mode inside a larger graph

### custom-subgraph

A research assistant with three steps: research a topic, plan an outline, and write a summary. Only the research step
uses code mode. Its program runs several web searches at once, and its result goes straight to the planning step,
as in [Using the program's result in your own nodes](../docs/guide.md#using-the-programs-result-in-your-own-nodes).

```sh
mise run custom-subgraph "the history of artificial intelligence"
```

### banking

A banking assistant that first decides whether a request is a money transfer or a question about spending, then
sends it to one of two code-mode subgraphs. Each subgraph has its own tools, so the spending subgraph can't send
money. This is the graph drawn in
[Where code mode sits in the agent's graph](../docs/guide.md#where-code-mode-sits-in-the-agents-graph). Transfers use
a [call key](../docs/guide.md#tools-that-must-not-run-twice) so a crash never sends money twice.

```sh
mise run banking "Send 25 euros to Daniel for dinner"
```

### projectgen

An agent that generates a small software project, checks that it builds, and fixes it if not. Its tools write files
and run commands, and each one is safe to run again after a crash.

```sh
mise run projectgen "a Kotlin hello-world app"
```

## Surviving crashes

These examples use [durable code mode](../docs/guide.md#surviving-a-crash-durable-code-mode).

### journal-memory

A billing agent whose program charges five customers. The example crashes it during the fourth charge, then runs it
again in the same process. The second attempt doesn't charge the first customers again. Everything is kept in memory.

```sh
mise run journal-memory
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

[support](support) isn't an example. It holds the OpenCode Go client that the live runs share.
