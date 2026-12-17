package dev.alessandrojcm.banking

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphBuilderBase
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMRequestStructured
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.PersistenceStorageProvider
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.model.StructureFixingParser
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeToolSelection
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.serialization.builtins.serializer

/** Room for the classify request, the program, and the final answer. */
private const val MAX_AGENT_ITERATIONS = 20

/** How many times the classifier may ask the LLM to fix a malformed structured response. */
private const val STRUCTURE_FIXING_RETRIES = 2

private val SYSTEM_PROMPT =
    """
    You are a banking assistant interacting with a user (userId=123).
    Your goal is to understand the user's request and determine whether it can be fulfilled using the available tools.
    Do all of your work by writing a single program for the ${CodeModeTool.NAME} tool that calls the tools, then answer
    with its result. If the task cannot be performed with the tools available, respond with "Can't perform the task."
    """.trimIndent()

/**
 * The one [CodeModeTool] whose program calls every leaf tool. Its name is a fixed constant, and Koog resolves tools by
 * name, so two code-mode tools with different tool sets cannot coexist in one registry; the classifier uses structured
 * output (no tools), so one program covers both subgraphs. The mock executor builds a second instance with the same
 * descriptor, since it must encode the `run_code` tool call without running the agent's own.
 */
internal fun bankingCodeModeTool(sendMoney: SendMoneyTool = SendMoneyTool(TransferLedger())): CodeModeTool =
    CodeModeTool(
        MoneyTransferTools().asTools().map { it.descriptor } +
            sendMoney.descriptor +
            TransactionAnalysisTools().asTools().map { it.descriptor },
    )

/**
 * Builds a code-mode banking agent: a routing graph that classifies the request as a transfer or an analysis, then runs
 * the corresponding subgraph, whose LLM writes one `run_code` program calling the leaf tools.
 *
 * @param executor the LLM client both the classifier and the code-mode subgraphs call.
 * @param model the model for every LLM call, including the classifier's structure fixing.
 * @param params the prompt's LLM parameters.
 * @param ledger the idempotency store [SendMoneyTool] uses to apply each transfer once.
 * @param installFeatures more features for each agent instance, such as event handlers.
 */
fun bankingAgent(
    executor: PromptExecutor,
    model: LLModel,
    params: LLMParams = LLMParams(temperature = 0.0),
    ledger: TransferLedger = TransferLedger(),
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val sendMoney = SendMoneyTool(ledger)
    val codeMode = bankingCodeModeTool(sendMoney)
    return AIAgent(
        promptExecutor = executor,
        agentConfig =
            AIAgentConfig(
                prompt = prompt("banking", params) { system(SYSTEM_PROMPT) },
                model = model,
                maxAgentIterations = MAX_AGENT_ITERATIONS,
            ),
        strategy = bankingStrategy(codeMode, model),
        toolRegistry =
            ToolRegistry {
                tools(MoneyTransferTools())
                tool(sendMoney)
                tools(TransactionAnalysisTools())
                tool(codeMode)
            },
        installFeatures = installFeatures,
    )
}

/**
 * The transfers subgraph's task. A program cannot stop to ask the user, so the notebook's confirm-with-the-user turn
 * becomes a rule: the request itself is the confirmation when it names one recipient unambiguously; otherwise the
 * program sends nothing and returns the candidates for the answer to ask about.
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
 * The routing graph: classify the request, then run the transfers or the transaction-analysis subgraph. Both leaf
 * subgraphs are in code mode; the classifier uses structured output and no tools.
 */
private fun bankingStrategy(
    codeMode: CodeModeTool,
    model: LLModel,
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

        val transfer by
            subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
                toolLoop(nodeExecuteToolsInCodeMode())
            }
        val analysis by
            subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
                toolLoop(nodeExecuteToolsInCodeMode())
            }

        edge(nodeStart forwardTo classify)
        edge(
            classify forwardTo transfer
                onCondition { it.requestType == RequestType.Transfer }
                transformed { transferTask(it) },
        )
        edge(
            classify forwardTo analysis
                onCondition { it.requestType == RequestType.Analytics }
                transformed { analysisTask(it) },
        )
        edge(transfer forwardTo nodeFinish)
        edge(analysis forwardTo nodeFinish)
    }

/**
 * The code-mode loop, as in the calculator example: call the LLM, run the tools it asked for (one `run_code` program),
 * feed back the results, until it answers in text.
 */
private fun AIAgentSubgraphBuilderBase<String, String>.toolLoop(
    executeToolsNode: AIAgentNodeDelegate<ToolCalls, ReceivedToolResults>,
) {
    val callLLM by nodeLLMRequest()
    val executeTools by executeToolsNode
    val sendToolResults by nodeLLMSendToolResults()

    edge(nodeStart forwardTo callLLM)
    edge(callLLM forwardTo executeTools onToolCalls { true })
    edge(callLLM forwardTo nodeFinish onTextMessage { true })
    edge(executeTools forwardTo sendToolResults)
    edge(sendToolResults forwardTo executeTools onToolCalls { true })
    edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
}

/**
 * Where a durable banking agent keeps its state: Koog's graph [checkpoints], and code mode's program [journal] and
 * interpreter [snapshots]. [onProgramRun] hears how each program run went (calls replayed, calls run live, failure).
 */
class BankingDurability(
    val journal: JournalStore,
    val snapshots: SnapshotStore?,
    val checkpoints: PersistenceStorageProvider<*>,
    val onProgramRun: ProgramRunListener = ProgramRunListener {},
)

/**
 * The durable banking agent: a [SupervisedAgent] a supervisor runs, with Koog's [Persistence] checkpointing the graph
 * and [DurableCodeMode] journaling each program run. Share [durability]'s stores and [ledger] across every agent
 * instance that may recover the same sessions, so a retry resumes the program instead of re-sending a transfer.
 */
class DurableBanking(
    private val executor: PromptExecutor,
    private val model: LLModel,
    private val params: LLMParams,
    private val ledger: TransferLedger,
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
        bankingAgent(executor, model, params, ledger) {
            install(Persistence) {
                storage = durability.checkpoints
                enableAutomaticPersistence = true
            }
            install(DurableCodeMode) {
                journal = durability.journal
                snapshots = durability.snapshots
                onProgramRun(durability.onProgramRun)
            }
            installFeatures()
        }

    companion object {
        /** The name [supervised] is registered under. */
        const val NAME: String = "banking"
    }
}
