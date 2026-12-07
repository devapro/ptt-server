package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.domain.ChannelRegistry
import com.github.devapro.pttdroid.server.domain.PttSession
import com.github.devapro.pttdroid.server.routing.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class FamilyDirectoryTest {
    @Test fun admin_pin_requires_six_ascii_digits_and_must_differ_from_token() = runBlocking {
        val dir = Files.createTempDirectory("ptt-admin-password")
        try {
            val config = testConfig(accessToken = "relay-token").copy(
                adminPassword = "042719", channelFile = dir.resolve("channels.json").toString(),
            )
            val directory = ChannelDirectory(config, ChannelRegistry())
            assertTrue(directory.adminAllowed("042719"))
            assertFalse(directory.adminAllowed("042718"))
            assertFailsWith<IllegalArgumentException> { ChannelDirectory(config.copy(adminPassword = "abcdef"), ChannelRegistry()) }
            assertFailsWith<IllegalArgumentException> { ChannelDirectory(config.copy(adminPassword = "1234567"), ChannelRegistry()) }
            assertFailsWith<IllegalArgumentException> { ChannelDirectory(config.copy(accessToken = "042719"), ChannelRegistry()) }
            assertFailsWith<IllegalArgumentException> {
                ChannelDirectory(config.copy(adminPassword = "04271"), ChannelRegistry())
            }
            assertFailsWith<IllegalArgumentException> {
                ChannelDirectory(config.copy(adminPassword = config.accessToken), ChannelRegistry())
            }
        } finally { dir.toFile().deleteRecursively() }
    }


    @Test fun protects_and_revokes_and_persists() = runBlocking {
        val dir = Files.createTempDirectory("ptt-directory")
        try {
            val config = testConfig(accessToken = "relay").copy(adminPassword = "728159", channelFile = dir.resolve("channels.json").toString())
            val registry = ChannelRegistry()
            val catalog = ChannelDirectory(config, registry)
            var revoked = false
            assertNull(catalog.admit(1, null) { registry.joinChannel(1, PttSession("old", "Old", 8) { revoked = true }) })
            val first = catalog.update(ChannelUpdate(0, listOf(ChannelEdit(1, "Giulia", true, "0042"), ChannelEdit(2, "Off", false))))
            assertTrue(revoked)
            assertTrue(first!!.channels.first().requiresPin)
            assertEquals("channel_pin_required", catalog.admit(1, null) { error("admitted") })
            assertEquals("channel_pin_invalid", catalog.admit(1, "1234") { error("admitted") })
            assertNull(catalog.admit(1, "0042") {})
            assertEquals("channel_disabled", catalog.admit(2, "0042") { error("admitted") })
            assertNull(catalog.update(ChannelUpdate(0, emptyList())))
            assertEquals("Giulia", ChannelDirectory(config, registry).catalog().channels.first().name)
            assertFalse(Files.readString(dir.resolve("channels.json")).contains("0042"))
        } finally { dir.toFile().deleteRecursively() }
    }
}
