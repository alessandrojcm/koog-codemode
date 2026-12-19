# Custom subgraph example

A Kotlin port of Koog's Java
[CustomSubgraphExample](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples-java/src/main/java/ai/koog/agents/example/subgraphs/CustomSubgraphExample.java).
Three subgraphs run in sequence:

1. **research**, in one of two modes (`ResearchMode`). Both search a fake web, answered from canned snippets
   (`WebSearchTools`), and hand plan the same `Research`, the search results.
   - `CODE_MODE` (the default): the library's `subgraphWithCodeMode<String, Research>`. The LLM sees only `run_code`,
     and writes one program that runs several `web_search` calls in parallel with `Promise.all`. The program returns
     `{ findings: [...] }`, and that value, decoded as `Research`, is the subgraph's output. The results reach the next
     subgraph as the tool returned them, without an LLM call to restate them. A program that fails or returns something
     else goes back to the LLM.
   - `TOOL_CALLING`, as Koog's example does it: Koog's `subgraphWithTask<String, Research>` over `web_search`. The LLM
     calls the search itself, a round trip per response (the calls of one response run in parallel), and finishes by
     restating the results as `Research`.
2. **plan**: Koog's `subgraphWithTask` with no tools, so the LLM sees only its finish tool, which returns an `Outline`.
3. **write**: the same, returning the summary.

`ResearchAssistantTest` uses Koog's mock executor. It checks the tools each subgraph offers in both modes, that plan
receives the research, and, with `Persistence`, `DurableCodeMode` and `LocalSupervisor`, that a session that crashed in
a search after three parallel searches were journaled replays those three, runs only the rest, and doesn't ask the LLM
for the program again.

Run it against OpenCode Go with `mise run custom-subgraph [--tool-calling] [topic]`; the canned results cover the
default topic, the history of artificial intelligence.

`compare` (`gradle :examples:custom-subgraph:compare --args="[runs] [MODE...]"`) researches the default topic in both
modes and prints each run's time, LLM calls, tool calls and tokens. A run is correct when its summary uses the research:
it mentions the Dartmouth workshop (or 1956), an AI winter, and deep learning (or the Transformer, or AlexNet).
