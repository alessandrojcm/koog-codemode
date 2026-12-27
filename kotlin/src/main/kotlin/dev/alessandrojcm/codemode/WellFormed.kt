package dev.alessandrojcm.codemode

/** What stands for an unpaired surrogate: U+FFFD, as psychoscript writes one in the JSON it hands the host. */
private const val REPLACEMENT = '\uFFFD'

/**
 * This string with each unpaired surrogate replaced by U+FFFD, or itself if it has none. Kotlin strings may hold half
 * of a surrogate pair, as `text.take(n)` leaves when it cuts an emoji in two, but Rust strings can't: the FFI fails to
 * convert one, so a tool result holding it would never reach the program. In a durable run, neither would any result
 * after it, which would wait for its turn.
 */
internal fun String.wellFormed(): String {
    if (indices.none(::isUnpairedSurrogate)) return this
    return String(CharArray(length) { index -> if (isUnpairedSurrogate(index)) REPLACEMENT else this[index] })
}

private fun String.isUnpairedSurrogate(index: Int): Boolean {
    val char = this[index]
    return when {
        char.isHighSurrogate() -> getOrNull(index + 1)?.isLowSurrogate() != true
        char.isLowSurrogate() -> getOrNull(index - 1)?.isHighSurrogate() != true
        else -> false
    }
}
