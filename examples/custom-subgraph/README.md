# Custom subgraph example

A Kotlin port of Koog's Java
[CustomSubgraphExample](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples-java/src/main/java/ai/koog/agents/example/subgraphs/CustomSubgraphExample.java),
with its research subgraph in code mode. Three subgraphs run in sequence:

1. **research** (code mode): the library's `subgraphWithCodeMode<String, Research>`. The LLM sees only `run_code`,
   and writes one program that runs several `web_search` calls in parallel with `Promise.all`. The search is fake,
   answered from canned snippets (`WebSearchTools`). The program returns `{ findings: [...] }`, and that value,
   decoded as `Research`, is the subgraph's output. The results reach the next subgraph as the tool returned them,
   without an LLM call to restate them. A program that fails or returns something else goes back to the LLM.
2. **plan**: Koog's `subgraphWithTask` with no tools, so the LLM sees only its finish tool, which returns an `Outline`.
3. **write**: the same, returning the summary.

`ResearchAssistantTest` uses Koog's mock executor. It checks the tools each subgraph offers, that plan receives the
program's value, and, with `Persistence`, `DurableCodeMode` and `LocalSupervisor`, that a session that crashed in a
search after three parallel searches were journaled replays those three, runs only the rest, and doesn't ask the LLM
for the program again.

Run it against OpenCode Go with `mise run custom-subgraph [topic]`; the canned results cover the default topic, the
history of artificial intelligence.
