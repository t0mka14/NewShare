package org.example.shared.model

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The optional component `version` must not break manifests or clients that predate it. */
class ComponentDescriptorJsonTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `a descriptor without version decodes with a null version`() {
        val decoded = json.decodeFromString(
            VersionCheckResponse.serializer(),
            """{"release":"1.0.0","components":[{"id":"app","target":"app","url":"u","checksum":"abc"}]}""",
        )
        assertNull(decoded.components.single().version)
    }

    @Test
    fun `a descriptor with version decodes it`() {
        val decoded = json.decodeFromString(
            ComponentDescriptor.serializer(),
            """{"id":"bundle","target":"@bundle","url":"u","checksum":"abc","version":"3f9a1c2e"}""",
        )
        assertEquals("3f9a1c2e", decoded.version)
    }

    @Test
    fun `a null version is not written, so old readers see the old shape`() {
        val encoded = Json.encodeToString(ComponentDescriptor.serializer(), ComponentDescriptor("app", "app", "u", "abc"))
        assertFalse(encoded.contains("version"), encoded)
        // An old strict decoder (no ignoreUnknownKeys) must still read what we write without a version.
        Json.decodeFromString(ComponentDescriptor.serializer(), encoded)
    }

    @Test
    fun `version pattern matches the backend allowlist`() {
        assertTrue(ComponentDescriptor.VERSION_PATTERN.matches("a1B2.c-d_e"))
        assertFalse(ComponentDescriptor.VERSION_PATTERN.matches(""))
        assertFalse(ComponentDescriptor.VERSION_PATTERN.matches("a b"))
        assertFalse(ComponentDescriptor.VERSION_PATTERN.matches("../x/y"))
        assertFalse(ComponentDescriptor.VERSION_PATTERN.matches("x".repeat(65)))
    }
}
