package dev.alessandrojcm.codemode.redis

import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.output.NestedMultiOutput
import io.lettuce.core.protocol.CommandArgs
import io.lettuce.core.protocol.ProtocolKeyword
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.containers.wait.strategy.WaitAllStrategy
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The Redis image every test runs: 7.2 or later for `WAITAOF`, 7.0 or later for script shebangs. */
private val REDIS_IMAGE = DockerImageName.parse("redis:8.4.10-alpine")

const val REDIS_PORT = 6379

/**
 * A Redis server in Docker, shared by the tests of one class (`@Container` on a static field), and the clients the
 * tests connect to it. Started with [arguments] for `redis-server`.
 */
class RedisContainer(
    vararg arguments: String,
) : GenericContainer<RedisContainer>(REDIS_IMAGE) {
    private val clients = mutableListOf<RedisClient>()
    private val prefixes = AtomicInteger()

    init {
        withExposedPorts(REDIS_PORT)
        withCommand("redis-server", *arguments)
        // Redis logs that it is ready before a VM's port forwarding (Colima, Docker Desktop) may reach it: wait for
        // both.
        waitingFor(
            WaitAllStrategy()
                .withStrategy(Wait.forLogMessage(".*Ready to accept connections.*", 1))
                .withStrategy(Wait.forListeningPort()),
        )
    }

    /** On [network], reachable from other containers as [alias]. */
    fun on(
        network: Network,
        alias: String,
    ): RedisContainer = withNetwork(network).withNetworkAliases(alias)

    val uri: RedisURI get() = RedisURI.create(host, getMappedPort(REDIS_PORT))

    /**
     * A new connection from a client of its own, as another node would have, named [name] in `CLIENT LIST`. Closed
     * when the container stops.
     */
    fun connect(
        name: String = "store",
        options: ClientOptions = ClientOptions.create(),
        uri: RedisURI = this.uri,
    ): StatefulRedisConnection<ByteArray, ByteArray> {
        val client = RedisClient.create(uri.also { it.clientName = name })
        client.options = options
        synchronized(clients) { clients += client }
        return client.connect(ByteArrayCodec.INSTANCE)
    }

    /** A connection for the test itself, to look at keys and to break things. */
    val admin: StatefulRedisConnection<String, String> by lazy {
        val client = RedisClient.create(uri.also { it.clientName = "admin" })
        synchronized(clients) { clients += client }
        client.connect(StringCodec.UTF8)
    }

    /** A connection most of a class's stores share. */
    val shared: StatefulRedisConnection<ByteArray, ByteArray> by lazy { connect() }

    /** A key prefix no other test of the class uses. */
    fun freshPrefix(): String = "t${prefixes.incrementAndGet()}:"

    override fun stop() {
        synchronized(clients) {
            clients.forEach { it.shutdown(Duration.ZERO, Duration.ofSeconds(2)) }
            clients.clear()
        }
        super.stop()
    }
}

/**
 * Whether the tests can run Redis: Docker is reachable, and runs Linux containers. A Windows runner's Docker runs
 * Windows containers, which can't run the Redis image, so the tests skip there instead of failing. Used with
 * `@EnabledIf`, next to `@Testcontainers(disabledWithoutDocker = true)`.
 */
object DockerCondition {
    @JvmStatic
    fun linuxContainers(): Boolean {
        val docker = DockerClientFactory.instance()
        return docker.isDockerAvailable && docker.info.osType == "linux"
    }

    /** The `@EnabledIf` reference to [linuxContainers]. */
    const val LINUX_CONTAINERS = "dev.alessandrojcm.codemode.redis.DockerCondition#linuxContainers"
}

/** A command by name, for the ones Lettuce has no method for, or none with the arguments a test needs. */
private class Keyword(
    private val name: String,
) : ProtocolKeyword {
    override fun getBytes(): ByteArray = name.encodeToByteArray()

    override fun toString(): String = name
}

/** Runs [command] with [arguments] and returns its reply, an array or a one-element list for a single value. */
fun StatefulRedisConnection<String, String>.execute(
    command: String,
    vararg arguments: String,
): List<Any?> {
    val args = CommandArgs(StringCodec.UTF8)
    arguments.forEach { val _ = args.add(it) }
    return sync().dispatch(Keyword(command), NestedMultiOutput(StringCodec.UTF8), args)
}

/** Threads for tests that race nodes against each other. Daemon threads, so they never keep the JVM alive. */
val raceThreads: CoroutineDispatcher =
    Executors
        .newCachedThreadPool { task -> Thread(task, "redis-test").apply { isDaemon = true } }
        .asCoroutineDispatcher()
