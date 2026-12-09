package io.whozoss.agentos.config

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.media.Discriminator
import io.swagger.v3.oas.models.media.Schema
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.swagger.v3.oas.annotations.media.Schema as SchemaAnnotation

class ContractNullabilityOpenApiCustomizerTest {

    @SchemaAnnotation(name = "NullabilityFixture")
    data class Fixture(
        val inferred: String? = null,
        @field:SchemaAnnotation(nullable = true) val flaggedOnly: String? = null,
        @param:SchemaAnnotation(types = ["string", "null"]) val explicitParam: String? = null,
        @field:SchemaAnnotation(types = ["string", "null"]) val explicitField: String? = null,
        val reference: Any? = null,
        @field:SchemaAnnotation(nullable = true) val flaggedEnum: String? = null,
        @field:SchemaAnnotation(nullable = true) val flaggedObject: Any? = null,
    )

    private val customizer = ContractNullabilityOpenApiCustomizer("io.whozoss.agentos.config")

    private fun nullable(type: String): Schema<Any> = Schema<Any>().types(linkedSetOf(type, "null"))

    private fun nullableRef(ref: String): Schema<Any> =
        Schema<Any>().description("kept").oneOf(listOf(Schema<Any>().`$ref`(ref), Schema<Any>().types(setOf("null"))))

    @Test
    fun `the contract of springdoc 2 is kept property by property`() {
        val fixture = Schema<Any>()
            .addProperty("inferred", nullable("string"))
            .addProperty("flaggedOnly", nullable("string"))
            .addProperty("explicitField", nullable("string"))
            .addProperty("explicitParam", nullable("string"))
            .addProperty("reference", nullableRef("#/components/schemas/Other"))
            .addProperty("flaggedEnum", nullableRef("#/components/schemas/Level"))
            .addProperty("flaggedObject", nullableRef("#/components/schemas/JsonNode"))
        val level = Schema<Any>().types(setOf("string")).apply { addEnumItemObject("LOW") }
        val openApi = OpenAPI().components(
            Components().addSchemas("NullabilityFixture", fixture).addSchemas("Level", level)
                .addSchemas("JsonNode", Schema<Any>()).addSchemas("Other", Schema<Any>()),
        )

        customizer.customise(openApi)

        val properties = fixture.properties
        assertEquals(setOf("string"), properties.getValue("inferred").types, "inferred from the Kotlin type")
        assertEquals(setOf("string"), properties.getValue("flaggedOnly").types, "springdoc 2 ignored a bare nullable")
        assertEquals(setOf("string", "null"), properties.getValue("explicitField").types)
        assertEquals(setOf("string", "null"), properties.getValue("explicitParam").types)
        val reference = properties.getValue("reference")
        assertNull(reference.oneOf)
        assertEquals("#/components/schemas/Other", reference.`$ref`)
        assertEquals("kept", reference.description)
        assertEquals(2, properties.getValue("flaggedEnum").oneOf?.size, "a nullable enum reference stays nullable")
        assertEquals("#/components/schemas/JsonNode", properties.getValue("flaggedObject").`$ref`)
    }

    @Test
    fun `a schema without a known class loses all inferred nullability`() {
        val unknown = Schema<Any>().addProperty("title", nullable("string"))
        customizer.customise(OpenAPI().components(Components().addSchemas("UnknownSchema", unknown)))
        assertEquals(setOf("string"), unknown.properties.getValue("title").types)
    }

    @Test
    fun `a subtype drops the discriminator and the fields it inherits unchanged`() {
        val parent = Schema<Any>()
            .discriminator(Discriminator().propertyName("authType"))
            .addProperty("authType", Schema<Any>().types(setOf("string")))
            .addProperty("id", Schema<Any>().types(setOf("string")))
            .addProperty("name", Schema<Any>().types(setOf("string")))
        val own = Schema<Any>()
            .addProperty("authType", nullable("string").apply { addEnumItemObject("API_KEY") })
            .addProperty("id", nullable("string"))
            .addProperty("name", Schema<Any>().types(setOf("string")).minLength(1))
            .addProperty("apiKey", nullable("string"))
        val subtype = Schema<Any>().allOf(listOf(Schema<Any>().`$ref`("#/components/schemas/AuthSettingDto"), own))
        val openApi = OpenAPI().components(
            Components().addSchemas("AuthSettingDto", parent).addSchemas("ApiKeyAuthSetting", subtype),
        )

        customizer.customise(openApi)

        val properties = own.properties
        assertFalse("authType" in properties)
        assertFalse("id" in properties)
        assertTrue("name" in properties, "a field that differs from the parent's is the subtype's own")
        assertEquals(setOf("string"), properties.getValue("apiKey").types)
    }
}
