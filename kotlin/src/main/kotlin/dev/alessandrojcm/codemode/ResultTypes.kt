package dev.alessandrojcm.codemode

import ai.koog.serialization.JavaClassToken
import ai.koog.serialization.JavaTypeToken
import ai.koog.serialization.KSerializerTypeToken
import ai.koog.serialization.KotlinClassToken
import ai.koog.serialization.KotlinTypeToken
import ai.koog.serialization.TypeToken
import ai.koog.serialization.annotations.InternalKoogSerializationApi
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.serializer
import kotlinx.serialization.serializerOrNull

/** The type a result renders as when its shape can't be worked out. */
internal const val UNKNOWN_TYPE: String = "unknown"

/**
 * How many objects deep a result type is spelled out; deeper objects render as `object`, so that one tool with a
 * large result doesn't crowd out the rest of the description.
 */
private const val MAX_RESULT_DEPTH = 3

/**
 * The result type as TypeScript, from its kotlinx.serialization descriptor: the JSON a program receives, as Koog's
 * default JSON encodes it (fields with a default may be left out; a sealed class's subclasses carry a `type`
 * discriminator). [UNKNOWN_TYPE] if the type has no serializer, or its shape is only known at run time.
 */
internal fun TypeToken.typeScript(): String =
    resultSerializer()?.descriptor?.typeScript(depth = 0, enclosing = emptySet()) ?: UNKNOWN_TYPE

@OptIn(InternalKoogSerializationApi::class, ExperimentalSerializationApi::class)
private fun TypeToken.resultSerializer(): KSerializer<*>? =
    when (this) {
        is KotlinTypeToken -> {
            serializerOrNull(type)
        }

        is JavaTypeToken -> {
            serializerOrNull(type)
        }

        is KSerializerTypeToken<*> -> {
            serializer
        }

        is KotlinClassToken -> {
            classSerializer(typeArguments) { arguments -> EmptySerializersModule().serializer(klass, arguments, false) }
        }

        is JavaClassToken -> {
            classSerializer(typeArguments) { arguments ->
                EmptySerializersModule().serializer(klass.kotlin, arguments, false)
            }
        }
    }

/** The serializer [build] makes from the serializers of [typeArguments], or `null` if one of them has none. */
private fun classSerializer(
    typeArguments: List<TypeToken>,
    build: (List<KSerializer<*>>) -> KSerializer<*>,
): KSerializer<*>? {
    val arguments = typeArguments.map { it.resultSerializer() ?: return null }
    return try {
        build(arguments)
    } catch (_: SerializationException) {
        null
    }
}

/**
 * This descriptor's JSON as TypeScript. [enclosing] holds the classes being spelled out around it, so that a
 * recursive type renders its recursion as [UNKNOWN_TYPE] rather than forever.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun SerialDescriptor.typeScript(
    depth: Int,
    enclosing: Set<String>,
): String {
    val type = nonNullTypeScript(depth, enclosing)
    return if (isNullable && type != UNKNOWN_TYPE) "$type | null" else type
}

@OptIn(ExperimentalSerializationApi::class)
private fun SerialDescriptor.nonNullTypeScript(
    depth: Int,
    enclosing: Set<String>,
): String {
    val name = serialName.removeSuffix("?")
    return when {
        // JsonElement and its kin describe themselves as polymorphic, but can be anything.
        name.startsWith("kotlinx.serialization.json.") || name in enclosing -> UNKNOWN_TYPE

        isInline -> getElementDescriptor(0).typeScript(depth, enclosing)

        else -> kind.typeScript(this, depth, enclosing + name)
    }
}

@OptIn(ExperimentalSerializationApi::class)
private fun SerialKind.typeScript(
    descriptor: SerialDescriptor,
    depth: Int,
    enclosing: Set<String>,
): String =
    when (this) {
        PrimitiveKind.BOOLEAN -> {
            "boolean"
        }

        PrimitiveKind.STRING, PrimitiveKind.CHAR -> {
            "string"
        }

        PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG, PrimitiveKind.FLOAT,
        PrimitiveKind.DOUBLE,
        -> {
            "number"
        }

        SerialKind.ENUM -> {
            descriptor.elementNames.joinToString(" | ") { "\"$it\"" }
        }

        StructureKind.LIST -> {
            "Array<${descriptor.getElementDescriptor(0).typeScript(depth, enclosing)}>"
        }

        StructureKind.MAP -> {
            "Record<string, ${descriptor.getElementDescriptor(1).typeScript(depth, enclosing)}>"
        }

        StructureKind.CLASS, StructureKind.OBJECT -> {
            descriptor.objectTypeScript(depth, enclosing, discriminator = null)
        }

        PolymorphicKind.SEALED -> {
            // Element 0 is the discriminator, element 1 holds a subclass per element, named by its serial name.
            val subclasses = descriptor.getElementDescriptor(1)
            (0 until subclasses.elementsCount).joinToString(" | ") { index ->
                subclasses
                    .getElementDescriptor(index)
                    .objectTypeScript(depth, enclosing, discriminator = subclasses.getElementName(index))
            }
        }

        PolymorphicKind.OPEN, SerialKind.CONTEXTUAL -> {
            UNKNOWN_TYPE
        }
    }

/** An object's fields, with a `type` field first for a sealed class's [discriminator]. */
@OptIn(ExperimentalSerializationApi::class)
private fun SerialDescriptor.objectTypeScript(
    depth: Int,
    enclosing: Set<String>,
    discriminator: String?,
): String {
    if (depth >= MAX_RESULT_DEPTH) return "object"
    val fields =
        listOfNotNull(discriminator?.let { "type: \"$it\"" }) +
            (0 until elementsCount).map { index ->
                val optional = if (isElementOptional(index)) "?" else ""
                val type = getElementDescriptor(index).typeScript(depth + 1, enclosing)
                "${getElementName(index)}$optional: $type"
            }
    return if (fields.isEmpty()) "{}" else fields.joinToString(prefix = "{ ", postfix = " }")
}
