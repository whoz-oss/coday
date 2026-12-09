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
 * - a property stays nullable only when its Kotlin declaration says so explicitly, with `@Schema(nullable = true)`
 *   or `@Schema(types = [..., "null"])` on the field or the constructor parameter, as before the upgrade;
 * - in a subtype, the discriminator and the fields identical to the parent's are dropped: they are inherited.
 *
 * Moving the contract to the inferred nullability is a separate, deliberate change: remove this bean then.
 */
class ContractNullabilityOpenApiCustomizer(
    private val basePackage: String,
) : OpenApiCustomizer {

    /** Schema name -> properties declared nullable explicitly. Built once, on the first spec request. */
    private val explicitNullable: Map<String, Set<String>> by lazy { scanExplicitNullable() }

    override fun customise(openApi: OpenAPI) {
        val schemas = openApi.components?.schemas ?: return
        schemas.forEach { (name, schema) ->
            val keep = explicitNullable[name].orEmpty()
            stripInferredNullability(schema, keep)
            schema.allOf?.forEach { part -> stripInferredNullability(part, keep) }
        }
        schemas.values.forEach { schema -> dropInheritedCopies(schema, schemas) }
    }

    private fun stripInferredNullability(schema: Schema<*>, keep: Set<String>) {
        schema.properties?.forEach { (name, property) -> if (name !in keep) stripNull(property) }
    }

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

    private fun scanExplicitNullable(): Map<String, Set<String>> {
        val scanner = ClassPathScanningCandidateComponentProvider(false).apply { addIncludeFilter { _, _ -> true } }
        val result = mutableMapOf<String, MutableSet<String>>()
        scanner.findCandidateComponents(basePackage).forEach { definition ->
            val className = definition.beanClassName ?: return@forEach
            val type = runCatching { Class.forName(className, false, javaClass.classLoader) }.getOrNull() ?: return@forEach
            val explicit = explicitNullableProperties(type)
            if (explicit.isEmpty()) return@forEach
            val schemaName = type.getAnnotation(SchemaAnnotation::class.java)?.name?.takeIf { it.isNotBlank() } ?: type.simpleName
            result.getOrPut(schemaName) { mutableSetOf() } += explicit
        }
        return result
    }

    private fun explicitNullableProperties(type: Class<*>): Set<String> {
        val fromFields = generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filter { it.getAnnotation(SchemaAnnotation::class.java)?.isExplicitlyNullable() == true }
            .map { it.name }
            .toList()
        val fromParameters = runCatching {
            type.kotlin.primaryConstructor?.parameters.orEmpty()
                .filter { it.findAnnotation<SchemaAnnotation>()?.isExplicitlyNullable() == true }
                .mapNotNull { it.name }
        }.getOrDefault(emptyList())
        return (fromFields + fromParameters).toSet()
    }

    private fun SchemaAnnotation.isExplicitlyNullable(): Boolean = nullable || NULL in types

    private companion object {
        const val NULL = "null"
    }
}
