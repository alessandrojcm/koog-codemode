package dev.alessandrojcm.codemode

/**
 * Code mode is wired into the agent so that it would quietly misbehave, such as
 * [CodeModeTracing] installed before a feature that replaces the agent's environment. Running the agent again fails
 * the same way, so the supervisors don't retry it; fix the agent's setup instead.
 * [DurableCodeModeSetupException][dev.alessandrojcm.codemode.durable.DurableCodeModeSetupException] is the durable
 * kind.
 */
public open class CodeModeSetupException(
    message: String,
) : IllegalStateException(message)
