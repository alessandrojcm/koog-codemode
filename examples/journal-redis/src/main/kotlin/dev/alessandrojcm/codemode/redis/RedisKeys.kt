package dev.alessandrojcm.codemode.redis

/**
 * The Redis keys of one key prefix. Each program run has four:
 *
 * - `<prefix>{<runId>}:run`, a hash: `programHash`, `seed`, `startEpochMs`, `codeModeTool` if the header names one,
 *   `epoch`, and `output` once finished;
 * - `<prefix>{<runId>}:records`, a list of the journal's records in append order, each a JSON object;
 * - `<prefix>{<runId>}:index`, a hash enforcing uniqueness: `seq:<seq>` holds the record's call id, `call:<callId>`
 *   its seq;
 * - `<prefix>{<runId>}:snapshots`, a hash of the run's snapshots: `delivered:<build>` and `bytes:<build>` per build.
 *
 * The braces make the run id a hash tag, so all of a run's keys hash to one slot, as Redis Cluster requires of the
 * keys one script touches. In the run id, `%`, `{` and `}` are written `%25`, `%7B` and `%7D`, so a run id can't end
 * the tag early. The prefix may not contain braces.
 */
internal class RedisKeys(
    val prefix: String,
) {
    init {
        require('{' !in prefix && '}' !in prefix) { "Key prefix '$prefix' must not contain '{' or '}'" }
    }

    fun run(runId: String): ByteArray = key(runId, "run")

    fun records(runId: String): ByteArray = key(runId, "records")

    fun index(runId: String): ByteArray = key(runId, "index")

    fun snapshots(runId: String): ByteArray = key(runId, "snapshots")

    /** A `SCAN` pattern matching the run hashes of the run ids that start with [runIdPrefix]. */
    fun runsStartingWith(runIdPrefix: String): ByteArray = "${glob(prefix)}{${glob(tag(runIdPrefix))}*}:run".bytes()

    /** The run id whose run hash is [key], if it is one of this prefix's run hashes. */
    fun runIdOf(key: ByteArray): String? {
        val text = key.decodeToString()
        val start = "$prefix{"
        val end = "}:run"
        if (!text.startsWith(start) || !text.endsWith(end) || text.length < start.length + end.length) return null
        return untag(text.substring(start.length, text.length - end.length))
    }

    private fun key(
        runId: String,
        suffix: String,
    ): ByteArray = "$prefix{${tag(runId)}}:$suffix".encodeToByteArray()

    /** [text] with the characters a `SCAN` pattern treats specially escaped, so each matches only itself. */
    private fun glob(text: String): String = text.replace(Regex("""[\\*?\[\]^]"""), """\\$0""")

    private fun untag(tag: String): String =
        tag
            .replace("%7D", "}")
            .replace("%7B", "{")
            .replace("%25", "%")

    private fun tag(runId: String): String =
        runId
            .replace("%", "%25")
            .replace("{", "%7B")
            .replace("}", "%7D")
}
