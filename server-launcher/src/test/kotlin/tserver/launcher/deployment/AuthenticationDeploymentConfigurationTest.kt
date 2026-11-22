package tserver.launcher.deployment

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class AuthenticationDeploymentConfigurationTest {
    @TempDir lateinit var directory: Path
    private fun config(): JsonObject = JsonParser.parseString("""{
        "cluster":"local","server":"one","publicHost":"127.0.0.1","controlPort":53000,
        "controlBind":"127.0.0.1","tokenEnv":"PATH","authenticationRequired":true,"peers":[],
        "rooms":[
          {"id":"entry-a","role":"ENTRY","backend":"PROTOCOL","port":53001,"capacity":8,"content":"base","routePool":"games","pools":[],"modSyncPort":0},
          {"id":"game-a","role":"GAME","backend":"OFFICIAL","port":53002,"capacity":8,"content":"base","pools":["games"],"modSyncPort":0,"reconnectInMatch":true},
          {"id":"game-b","role":"GAME","backend":"OFFICIAL","port":53003,"capacity":8,"content":"base","pools":["games"],"modSyncPort":0}
        ]} """).asJsonObject
    private fun load(body: JsonObject): DeploymentConfiguration {
        val file = directory.resolve("deployment.json")
        Files.writeString(file, body.toString(), Charsets.UTF_8)
        return DeploymentConfiguration.load(file)
    }
    @Test fun authenticatedPoolCanContainMultipleGameTargets() {
        val value = load(config())
        assertTrue(value.authenticationRequired); assertEquals(3, value.rooms.size)
        assertFalse(value.rooms[1].joinInMatch); assertTrue(value.rooms[1].reconnectInMatch)
        assertFalse(value.rooms[2].reconnectInMatch)
    }
    @Test fun authenticationDoesNotImposeOneInstancePerTemplate() {
        val body = config()
        body.getAsJsonArray("rooms")[2].asJsonObject.apply { addProperty("min", 1); addProperty("max", 2) }
        assertEquals(2, load(body).rooms[2].max)
    }
    @Test fun oldBusinessModeNeverSilentlyFallsBackToUnauthenticated() {
        for (enabled in listOf(true, false)) {
            val body = config().apply { remove("authenticationRequired"); addProperty("testNamePassword", enabled) }
            val error = assertThrows(IllegalArgumentException::class.java) { load(body) }
            assertTrue(error.message.orEmpty().contains("testNamePassword"))
        }
    }
    @Test fun participantRecoveryNeedsAnAuthenticatedGameBackend() {
        val body = config().apply { addProperty("authenticationRequired", false) }
        assertThrows(IllegalArgumentException::class.java) { load(body) }
        val entryRecovery = config()
        entryRecovery.getAsJsonArray("rooms")[0].asJsonObject.addProperty("reconnectInMatch", true)
        assertThrows(IllegalArgumentException::class.java) { load(entryRecovery) }
    }
    @Test fun explicitlyUnimplementedRemoteTrustPropagationIsRejected() {
        val body = config()
        body.getAsJsonArray("rooms")[0].asJsonObject.addProperty("routeCluster", "another-cluster")
        val error = assertThrows(IllegalArgumentException::class.java) { load(body) }
        assertTrue(error.message.orEmpty().contains("local authority transport"))
    }
}
