package dev.alessandrojcm.customsubgraph

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import kotlinx.serialization.Serializable

/** What one search found: the query, and a snippet per matching article. */
@Serializable
data class SearchResult(
    val query: String,
    val snippets: List<String>,
)

/**
 * A fake web search over [corpus], canned snippets by keyword, so the example needs no search API. A query matches
 * every keyword it contains, ignoring case; a query matching none gets [NO_RESULTS].
 *
 * [onSearch] sees each query before it is answered, for tests to watch or fail a search.
 */
@LLMDescription("Web search")
class WebSearchTools(
    private val corpus: Map<String, List<String>> = CANNED_RESULTS,
    private val onSearch: suspend (query: String) -> Unit = {},
) : ToolSet {
    @LLMDescription(
        "Searches the web. Returns an object { query: string, snippets: string[] } with a snippet per article found.",
    )
    @Tool(WEB_SEARCH)
    suspend fun webSearch(
        @LLMDescription("The search query.") query: String,
    ): SearchResult {
        onSearch(query)
        val snippets =
            corpus.entries
                .filter { (keyword, _) -> query.contains(keyword, ignoreCase = true) }
                .flatMap { it.value }
                .ifEmpty { listOf(NO_RESULTS) }
        return SearchResult(query, snippets)
    }

    companion object {
        /** The search tool's name, as a program calls it: `tools.web_search({ query })`. */
        const val WEB_SEARCH: String = "web_search"

        /** The one snippet of a search that matched nothing. */
        const val NO_RESULTS: String = "No relevant articles found."

        /** Canned articles on the default topic, the history of artificial intelligence, by keyword. */
        val CANNED_RESULTS: Map<String, List<String>> =
            mapOf(
                "dartmouth" to
                    listOf(
                        "The 1956 Dartmouth workshop, organised by John McCarthy, named the field.",
                    ),
                "turing" to
                    listOf(
                        "Alan Turing's 1950 paper 'Computing Machinery and Intelligence' proposed the imitation game.",
                    ),
                "winter" to
                    listOf(
                        "Funding cuts after the 1973 Lighthill report started the first AI winter.",
                        "The collapse of the Lisp machine market in 1987 started the second AI winter.",
                    ),
                "expert system" to listOf("Expert systems such as XCON brought AI into industry in the 1980s."),
                "deep learning" to
                    listOf(
                        "AlexNet won ImageNet 2012 by a wide margin, starting the deep learning boom.",
                        "The 2017 Transformer architecture underlies today's large language models.",
                    ),
                "neural network" to listOf("Rumelhart, Hinton and Williams popularised backpropagation in 1986."),
                "history" to listOf("AI research has alternated between optimism and disappointment since the 1950s."),
            )
    }
}
