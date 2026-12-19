package dev.alessandrojcm.banking

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphDelegate
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMRequestStructured
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.model.StructureFixingParser
import ai.koog.prompt.llm.LLModel
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.subgraphWithCodeMode
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.examples.support.GoModel
import kotlinx.serialization.builtins.serializer

/** How many times the classifier may ask the LLM to fix a malformed structured response. */
private const val STRUCTURE_FIXING_RETRIES = 2

/** The system prompt both modes share; [BankingMode.instructions] says how to use the tools. */
private fun systemPrompt(mode: BankingMode): String =
    """
    You are a banking assistant interacting with a user (userId=123).
    Your goal is to understand the user's request and determine whether it can be fulfilled using the available tools.
    ${mode.instructions} If the task cannot be performed with the tools available, respond with "Can't perform the
    task."
    """.trimIndent()

/**
 * How the transfers and analysis subgraphs do their work. The routing graph, the classifier and each subgraph's task
 * are the same in both modes.
 */
enum class BankingMode(
    internal val instructions: String,
    internal val maxAgentIterations: Int,
) {
    /**
     * The "before": as in Koog's notebook, the LLM calls the leaf tools itself, one round trip per batch of calls.
     * The analysis subgraph gets the notebook's [NotebookTransactionAnalysisTools], text plus `sumArray`, and
     * `sendMoney` is not idempotent, as there is no call key outside a program. The notebook's 50 iterations.
     */
    TOOL_CALLING("Call the tools you need, then answer from their results.", maxAgentIterations = 50),

    /**
     * The "after": the LLM writes one program per subgraph for its code-mode tool, which calls the leaf tools; room
     * for the classify request, the program, and the final answer.
     */
    CODE_MODE(
        "Do all of your work by writing a single program for the code-mode tool you are given, which calls the " +
            "tools, then answer with its result.",
        maxAgentIterations = 20,
    ),
}

/** The transfers subgraph's code-mode tool, whose programs look up contacts and send money. */
internal const val TRANSFER_CODE = "run_transfer_code"

/** The analysis subgraph's code-mode tool, whose programs read transactions: they can't send money. */
internal const val ANALYSIS_CODE = "run_analysis_code"

/**
 * Builds a banking agent: a routing graph that classifies the request as a transfer or an analysis, then runs the
 * corresponding subgraph. In [BankingMode.CODE_MODE] (the default) the subgraph's LLM writes one program calling the
 * leaf tools; in [BankingMode.TOOL_CALLING] it calls them itself.
 *
 * @param executor the LLM client both the classifier and the subgraphs call.
 * @param llm the model for every LLM call, including the classifier's structure fixing, and the prompt's parameters;
 *   keep its temperature low, as the notebook does for financial operations.
 * @param payments the payment system [SendMoneyTool] sends each transfer through: once per call key in code mode.
 * @param mode how the subgraphs call the leaf tools.
 * @param installFeatures more features for each agent instance, such as event handlers.
 */
fun bankingAgent(
    executor: PromptExecutor,
    llm: GoModel,
    payments: Payments = Payments(),
    mode: BankingMode = BankingMode.CODE_MODE,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val (strategy, toolRegistry) =
        when (mode) {
            BankingMode.TOOL_CALLING -> {
                val transferTools = MoneyTransferTools().asTools() + SendMoneyTool(payments, keyed = false)
                val analysisTools = NotebookTransactionAnalysisTools().asTools()
                val strategy =
                    bankingStrategy(
                        llm.model,
                        subgraphWithToolCalling(transferTools, "transfer"),
                        subgraphWithToolCalling(analysisTools, "analysis"),
                    )
                strategy to ToolRegistry { tools(transferTools + analysisTools) }
            }

            BankingMode.CODE_MODE -> {
                val transfers =
                    CodeModeTool(MoneyTransferTools().asTools() + SendMoneyTool(payments), name = TRANSFER_CODE)
                val analysis = CodeModeTool(TransactionAnalysisTools().asTools(), name = ANALYSIS_CODE)
                val strategy =
                    bankingStrategy(
                        llm.model,
                        subgraphWithCodeMode(transfers, "transfer"),
                        subgraphWithCodeMode(analysis, "analysis"),
                    )
                strategy to transfers.toolRegistry + analysis.toolRegistry
            }
        }
    return AIAgent(
        promptExecutor = executor,
        agentConfig =
            AIAgentConfig(
                prompt = prompt("banking", llm.params) { system(systemPrompt(mode)) },
                model = llm.model,
                maxAgentIterations = mode.maxAgentIterations,
            ),
        strategy = strategy,
        toolRegistry = toolRegistry,
        installFeatures = installFeatures,
    )
}

/**
 * A subgraph that does its input as a task by plain tool calling, seeing only [tools]: the same loop as code mode's
 * `subgraphWithCodeMode` (ask the LLM, run the calls it makes in parallel, send their results, until it answers in
 * text), with the leaf tools in place of the code-mode tool.
 */
private fun subgraphWithToolCalling(
    tools: List<ToolBase<*, *>>,
    name: String,
): AIAgentSubgraphDelegate<String, String> =
    subgraph(name, tools = tools) {
        val callLLM by nodeLLMRequest("$name-request")
        val executeTools by nodeExecuteTools("$name-execute-tools", parallel = true)
        val sendToolResults by nodeLLMSendToolResults("$name-send-tool-results")
        edge(nodeStart forwardTo callLLM)
        // Tool-call edges come first: edges are tried in order, and a response with text and tool calls must run them.
        edge(callLLM forwardTo executeTools onToolCalls { true })
        edge(callLLM forwardTo nodeFinish onTextMessage { true })
        edge(executeTools forwardTo sendToolResults)
        edge(sendToolResults forwardTo executeTools onToolCalls { true })
        edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
    }

/**
 * The transfers subgraph's task, in both modes. A program cannot stop to ask the user, and neither mode gives the LLM
 * the notebook's `AskUser` tool, so the notebook's confirm-with-the-user turn becomes a rule: the request itself is the
 * confirmation when it names one recipient unambiguously; otherwise nothing is sent and the answer asks about the
 * candidates.
 */
internal fun transferTask(request: ClassifiedBankRequest): String =
    "Transfer request: ${request.userRequest}\n" +
        "The request is the user's confirmation if exactly one contact matches the recipient: then send with " +
        "confirmed=true. If several or none match, send nothing and answer with the candidates."

/** The analysis subgraph's task, with the date and categories the notebook puts in its analysis prompt. */
internal fun analysisTask(request: ClassifiedBankRequest): String =
    "Analysis request: ${request.userRequest}\n" +
        "Today is $TODAY. Available categories for transactions: ${TransactionCategory.availableTitles()}"

/**
 * The routing graph: classify the request, then run the [transferBranch] or the [analysisBranch] subgraph. Each branch
 * sees only its own tools (in code mode, its own code-mode tool), so an analysis can't send money; the classifier uses
 * structured output and no tools.
 */
private fun bankingStrategy(
    model: LLModel,
    transferBranch: AIAgentSubgraphDelegate<String, String>,
    analysisBranch: AIAgentSubgraphDelegate<String, String>,
): AIAgentGraphStrategy<String, String> =
    strategy<String, String>("banking") {
        val classify by
            subgraph<String, ClassifiedBankRequest> {
                val requestClassification by
                    nodeLLMRequestStructured<ClassifiedBankRequest>(
                        examples =
                            listOf(
                                ClassifiedBankRequest(
                                    requestType = RequestType.Transfer,
                                    userRequest = "Send 25 euros to Daniel for dinner at the restaurant.",
                                ),
                                ClassifiedBankRequest(
                                    requestType = RequestType.Analytics,
                                    userRequest = "Provide transaction overview for the last month",
                                ),
                            ),
                        fixingParser = StructureFixingParser(model, STRUCTURE_FIXING_RETRIES),
                    )
                edge(nodeStart forwardTo requestClassification)
                // A request the fixing parser could not classify fails the run, as there is no one to ask.
                edge(requestClassification forwardTo nodeFinish transformed { it.getOrThrow().data })
            }

        val transfer by transferBranch
        val analyze by analysisBranch

        edge(nodeStart forwardTo classify)
        edge(
            classify forwardTo transfer
                onCondition { it.requestType == RequestType.Transfer }
                transformed { transferTask(it) },
        )
        edge(
            classify forwardTo analyze
                onCondition { it.requestType == RequestType.Analytics }
                transformed { analysisTask(it) },
        )
        edge(transfer forwardTo nodeFinish)
        edge(analyze forwardTo nodeFinish)
    }

/**
 * Where a durable banking agent keeps its state, Koog's graph checkpoints and code mode's program journals and
 * snapshots, in [storage]; [onProgramRun] hears how each program run went (calls replayed, calls run live, failure).
 */
class BankingDurability(
    val storage: DurableStorage,
    val onProgramRun: ProgramRunListener = ProgramRunListener {},
)

/**
 * The durable banking agent: a [SupervisedAgent] a supervisor runs, with Koog's `Persistence` checkpointing the graph
 * and `DurableCodeMode` journaling each program run. Share [durability]'s stores and [payments] across every agent
 * instance that may recover the same sessions, so a retry resumes the program instead of re-sending a transfer.
 */
class DurableBanking(
    private val executor: PromptExecutor,
    private val llm: GoModel,
    private val payments: Payments,
    private val durability: BankingDurability,
    private val installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
) {
    /** What a supervisor runs: a fresh agent instance per attempt, run with the session id as Koog's. */
    val supervised: SupervisedAgent<String, String> =
        SupervisedAgent(NAME, String.serializer(), String.serializer()) { request, sessionId ->
            agent().use { it.run(request, sessionId) }
        }

    /** A new agent instance sharing this durable storage. */
    fun agent(): GraphAIAgent<String, String> =
        bankingAgent(executor, llm, payments) {
            installFeatures()
            installDurableCodeMode(durability.storage) { onProgramRun(durability.onProgramRun) }
        }

    companion object {
        /** The name [supervised] is registered under. */
        const val NAME: String = "banking"
    }
}
