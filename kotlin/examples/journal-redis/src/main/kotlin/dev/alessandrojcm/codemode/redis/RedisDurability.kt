package dev.alessandrojcm.codemode.redis

import io.lettuce.core.RedisException
import io.lettuce.core.api.async.RedisAsyncCommands
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.output.IntegerListOutput
import io.lettuce.core.protocol.CommandArgs
import io.lettuce.core.protocol.ProtocolKeyword
import kotlinx.coroutines.future.await
import kotlin.time.Duration

/**
 * When a [RedisJournalStore] write (`claim`, `recordCall`, `complete` or `delete`) returns: how durable "durable" is.
 *
 * Redis acknowledges a write once the primary has applied it in memory. It reaches disk later: with AOF, at the next
 * fsync, every second by default (`appendfsync everysec`), or before the reply only with `appendfsync always`;
 * with RDB alone, at the next snapshot. Replicas receive it asynchronously. So by default an acknowledged write can be
 * lost: by a crash of the primary within the fsync window, or by a failover to a replica that hadn't received it.
 *
 * The [JournalStore][dev.alessandrojcm.codemode.durable.JournalStore] contract asks for a write to be durable before
 * it returns: the library hands a tool result to the program as soon as its append returns. [Fsynced] and
 * [Replicated] make the store wait, after each write, with `WAITAOF` or `WAIT` on its connection, and throw
 * [RedisDurabilityException] if the wait times out short. Neither turns Redis into a consensus store: `WAIT` makes a
 * lost write unlikely across a failover, not impossible, and only `appendfsync always` or [Fsynced] on the primary
 * survive a crash of it.
 */
public sealed interface RedisDurability {
    /**
     * Return once the primary has applied the write. Durable only as far as the server's configuration makes it: with
     * `appendonly yes` and `appendfsync always` a write is on disk before Redis replies; otherwise a crash or failover
     * can lose it.
     */
    public data object Applied : RedisDurability

    /**
     * Return once the primary's AOF, and that of at least [replicas] replicas, has fsynced the write (`WAITAOF 1
     * <replicas> <timeout>`, Redis 7.2 or later). The primary needs `appendonly yes`, and those replicas too.
     *
     * @property replicas how many replicas must have fsynced the write as well, 0 or more.
     * @property timeout how long to wait; longer than the fsync interval, a second by default.
     */
    public data class Fsynced(
        val replicas: Int = 0,
        val timeout: Duration,
    ) : RedisDurability {
        init {
            require(replicas >= 0) { "replicas must not be negative, was $replicas" }
            require(timeout.isPositive() && timeout.isFinite()) { "timeout must be positive and finite, was $timeout" }
        }
    }

    /**
     * Return once at least [replicas] replicas have received the write (`WAIT <replicas> <timeout>`). Survives a
     * failover to one of them, as long as the failover picks one that has it; not a crash of every node before they
     * write to disk.
     *
     * @property replicas how many replicas must have received the write, at least 1.
     * @property timeout how long to wait.
     */
    public data class Replicated(
        val replicas: Int,
        val timeout: Duration,
    ) : RedisDurability {
        init {
            require(replicas >= 1) { "replicas must be at least 1, was $replicas" }
            require(timeout.isPositive() && timeout.isFinite()) { "timeout must be positive and finite, was $timeout" }
        }
    }
}

/**
 * A write was applied by the primary but not confirmed as [durability] asks within its timeout. The write stands, and
 * other clients may already see it; it may or may not survive a crash or failover. The journal stays consistent
 * either way: the library abandons the program run, and a later claim replays whatever the journal holds.
 */
public class RedisDurabilityException(
    public val durability: RedisDurability,
    message: String,
) : RedisException(message)

/** `WAITAOF`, which Lettuce has no method for. */
private object WaitAof : ProtocolKeyword {
    private val name = "WAITAOF".encodeToByteArray()

    override fun getBytes(): ByteArray = name

    override fun toString(): String = "WAITAOF"
}

/**
 * Waits, as [durability] asks, until the writes this connection has sent so far are durable. `WAIT` and `WAITAOF`
 * cover every write sent before them on the connection, which includes the caller's.
 */
internal suspend fun RedisAsyncCommands<ByteArray, ByteArray>.awaitDurable(durability: RedisDurability) {
    when (durability) {
        RedisDurability.Applied -> {}

        is RedisDurability.Replicated -> {
            val acknowledged = waitForReplication(durability.replicas, durability.timeout.inWholeMilliseconds).await()
            if (acknowledged < durability.replicas) {
                throw RedisDurabilityException(
                    durability,
                    "Only $acknowledged of ${durability.replicas} replicas acknowledged the write within " +
                        "${durability.timeout}; it was applied, but may not survive a failover",
                )
            }
        }

        is RedisDurability.Fsynced -> {
            val args =
                CommandArgs(ByteArrayCodec.INSTANCE)
                    .add(1)
                    .add(durability.replicas.toLong())
                    .add(durability.timeout.inWholeMilliseconds)
            val (local, replicas) = dispatch(WaitAof, IntegerListOutput(ByteArrayCodec.INSTANCE), args).await()
            if (local < 1 || replicas < durability.replicas) {
                throw RedisDurabilityException(
                    durability,
                    "The write was fsynced by ${if (local < 1) "no" else "the"} primary and $replicas of " +
                        "${durability.replicas} replicas within ${durability.timeout}; it was applied, but may not " +
                        "survive a crash",
                )
            }
        }
    }
}
