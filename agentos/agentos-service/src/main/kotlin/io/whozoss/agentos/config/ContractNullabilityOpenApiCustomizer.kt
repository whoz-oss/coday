package io.whozoss.agentos.config

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.media.Schema
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.primaryConstructor
import io.swagger.v3.oas.annotations.media.Schema as SchemaAnnotation

/**
 * Keeps the published contract as it was before springdoc 3, which infers nullability from the Kotlin types.
 *
 * Springdoc 3 marks every `T?` property as nullable (`type: [T, "null"]`, or `oneOf: [$ref, {type: "null"}]`
 * next to a reference) and copies the discriminator and the inherited fields into every subtype of a
 * polymorphic schema. Both changed the generated clients (`| null` everywhere, a nullable discriminator), with
 * no change on the wire. This customizer undoes the two, so the contract only changes on purpose:
 *
 * - a property stays nullable only when springdoc 2 published it so: its Kotlin declaration lists `"null"` in
 *   `@Schema(types = [...])`, or it is an enum reference marked `@Schema(nullable = true)` (made nullable by
 *   `nullableEnumRefOpenApiCustomizer`). A bare `@Schema(nullable = true)` on any other property was ignored by
 *   springdoc 2 on OpenAPI 3.1, so it is ignored here too;
 * - in a subtype, the discriminator and the fields identical to the parent's are dropped: they are inherited.
 *
 * Moving the contract to the inferred nullability is a separate, deliberate change: remove this bean then.
 */
class ContractNullabilityOpenApiCustomizer(
    private val basePackage: String,
) : OpenApiCustomizer {

    /** Explicit nullability declared on the Kotlin properties of a schema. */
    private data class Declared(val nullTypes: Set<String>, val nullableFlag: Set<String>)

    /** Schema name -> declared nullability. Built once, on the first spec request. */
    private val declared: Map<String, Declared> by lazy { scanDeclared() }

    override fun customise(openApi: OpenAPI) {
        val schemas = openApi.components?.schemas ?: return
        val enumRefs = schemas.filterValues { !it.enum.isNullOrEmpty() }.keys.map { "#/components/schemas/$it" }.toSet()
        schemas.forEach { (name, schema) ->
            val declaredHere = declared[name]
            val parts = listOf(schema) + schema.allOf.orEmpty()
            parts.forEach { part ->
                part.properties?.forEach { (property, value) ->
                    val keep = declaredHere != null && (
                        property in declaredHere.nullTypes ||
                            (property in declaredHere.nullableFlag && value.referencesAny(enumRefs))
                        )
                    if (!keep) stripNull(value)
                }
            }
        }
        schemas.values.forEach { schema -> dropInheritedCopies(schema, schemas) }
    }

    private fun Schema<*>.referencesAny(refs: Set<String>): Boolean =
        `$ref` in refs || oneOf.orEmpty().any { it.`$ref` in refs }

    private fun stripNull(property: Schema<*>) {
        property.types?.let { types ->
            if (NULL in types && types.size > 1) property.types = LinkedHashSet(types - NULL)
        }
        property.nullable = null
        val oneOf = property.oneOf ?: return
        val reference = oneOf.singleOrNull { it.`$ref` != null }
        if (oneOf.size == 2 && reference != null && oneOf.any { it.types == setOf(NULL) }) {
            property.oneOf = null
            property.`$ref` = reference.`$ref`
        }
    }

    /** In `allOf: [$ref Parent, {properties}]` with a discriminated parent, removes what the subtype inherits. */
    private fun dropInheritedCopies(schema: Schema<*>, schemas: Map<String, Schema<*>>) {
        val allOf = schema.allOf ?: return
        val parent = allOf.firstNotNullOfOrNull { part -> part.`$ref`?.substringAfterLast('/')?.let(schemas::get) } ?: return
        val discriminator = parent.discriminator?.propertyName ?: return
        val inherited = parent.properties.orEmpty()
        allOf.filter { it.`$ref` == null }.forEach { own ->
            own.properties?.entries?.removeIf { (name, value) -> name == discriminator || inherited[name] == value }
        }
    }

    private fun scanDeclared(): Map<String, Declared> {
        val scanner = ClassPathScanningCandidateComponentProvider(false).apply { addIncludeFilter { _, _ -> true } }
        val result = mutableMapOf<String, Declared>()
        scanner.findCandidateComponents(basePackage).forEach { definition ->
            val className = definition.beanClassName ?: return@forEach
            val type = runCatching { Class.forName(className, false, javaClass.classLoader) }.getOrNull() ?: return@forEach
            val annotations = propertyAnnotations(type)
            if (annotations.isEmpty()) return@forEach
            val schemaName = type.getAnnotation(SchemaAnnotation::class.java)?.name?.takeIf { it.isNotBlank() } ?: type.simpleName
            val current = result[schemaName] ?: Declared(emptySet(), emptySet())
            result[schemaName] = Declared(
                nullTypes = current.nullTypes + annotations.filter { (_, a) -> NULL in a.types }.map { it.first },
                nullableFlag = current.nullableFlag + annotations.filter { (_, a) -> a.nullable }.map { it.first },
            )
        }
        return result
    }

    /** The `@Schema` of each property, on the field or on the primary constructor parameter. */
    private fun propertyAnnotations(type: Class<*>): List<Pair<String, SchemaAnnotation>> {
        val fromFields = generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .mapNotNull { field -> field.getAnnotation(SchemaAnnotation::class.java)?.let { field.name to it } }
            .toList()
        val fromParameters = runCatching {
            type.kotlin.primaryConstructor?.parameters.orEmpty().mapNotNull { parameter ->
                val annotation = parameter.findAnnotation<SchemaAnnotation>() ?: return@mapNotNull null
                parameter.name?.let { it to annotation }
            }
        }.getOrDefault(emptyList())
        return fromFields + fromParameters
    }
    private companion object {
        const val NULL = "null"
    }
}
