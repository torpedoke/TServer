package tserver.storage.jdbc

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.io.CancellationSignal
import tserver.api.storage.*
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginDescriptor
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * External consumer schema compatibility fixture for dark-forest-extraction only.
 * Uses the supplied artifact's real migration resources; does not execute its plugin classes
 * or prove arbitrary plugins/API binaries compatible. Run via externalPluginCompatibilityTest.
 */
@Tag("external-plugin")
class ExternalConsumerCompatibilityTest {
    private val signal = CancellationSignal { false }

    @Test fun `dark forest settlement migration accepts packaged plugin schema`(@TempDir root: Path) {
        val (descriptor, expectedMigrations) = packagedDarkForestSchema(root)
        val backend = SqliteStorageBackend(root.resolve("data"))
        try {
            val database = requireNotNull(backend.prepare(descriptor))
            val insert = SqlCommand(
                "INSERT INTO dark_forest_settlements(" +
                    "match_id,session_id,instance_id,game_generation,game_epoch,participant_id,player_id,player_name,slot,team," +
                    "result,known_value,unpriced_quantity,catalogue_version,items_json,big_gold_json,item_count,recorded_at" +
                    ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                listOf(
                    SqlValue.Text("match-cn"), SqlValue.Text("session"), SqlValue.Text("instance"),
                    SqlValue.Integer(1), SqlValue.Integer(7), SqlValue.Text("p0"), SqlValue.Text("player-cn"),
                    SqlValue.Text("测试玩家"), SqlValue.Integer(0), SqlValue.Integer(0), SqlValue.Text("SUCCESS"),
                    SqlValue.Integer(60900), SqlValue.Integer(1), SqlValue.Text("catalogue-v1"),
                    SqlValue.Text("[{\"resourceKey\":\"g_成功带出金条\",\"name\":\"金条\",\"quantity\":2,\"unitPrice\":30000,\"quality\":\"RED\"}]"),
                    SqlValue.Text("[{\"resourceKey\":\"g_成功带出金条\",\"name\":\"金条\",\"quantity\":2,\"unitPrice\":30000,\"quality\":\"RED\"}]"),
                    SqlValue.Integer(1), SqlValue.Text("2026-11-11T14:00:00Z"),
                ),
            )
            val written = database.write(MutationKey("settlement:test"), listOf(insert), signal)
            assertEquals(StorageWriteState.COMMITTED, written.state)
            val again = database.write(MutationKey("settlement:test"), listOf(insert), signal)
            assertEquals(StorageWriteState.ALREADY_COMMITTED, again.state)
            val rows = database.read(QuerySpec("SELECT player_name, known_value, items_json FROM dark_forest_settlements"), signal).rows!!.rows
            assertEquals(1, rows.size)
            assertEquals(SqlValue.Text("测试玩家"), rows.single()[0])
            assertEquals(SqlValue.Integer(60900), rows.single()[1])
            assertTrue((rows.single()[2] as SqlValue.Text).value.contains("金条"))
            // Schema 5 separates authenticated account ownership from legacy player/connection keys.
            val accountId = "d10c6d48-1103-4b87-8756-edbd0e35a822"
            val accountInsert = insert.copy(
                sql = insert.sql.replace("dark_forest_settlements", "dark_forest_account_settlements")
                    .replace("player_id", "account_id"),
                bindings = insert.bindings.toMutableList().apply { this[6] = SqlValue.Text(accountId) },
            )
            val accountCommands = listOf(
                accountInsert,
                SqlCommand(
                    "INSERT INTO dark_forest_account_wallets(account_id,balance,updated_at) VALUES(?,?,?)",
                    listOf(SqlValue.Text(accountId), SqlValue.Integer(60900), SqlValue.Text("now")),
                ),
                SqlCommand(
                    "INSERT INTO dark_forest_account_warehouse(account_id,slot,kind,item_key,display_name,quantity,updated_at) VALUES(?,?,?,?,?,?,?)",
                    listOf(SqlValue.Text(accountId), SqlValue.Integer(0), SqlValue.Text("MATERIAL"),
                        SqlValue.Text("g_成功带出金条"), SqlValue.Text("金条"), SqlValue.Integer(2), SqlValue.Text("now")),
                ),
                SqlCommand(
                    "INSERT INTO dark_forest_account_loadouts(account_id,slot,unit_type,updated_at) VALUES(?,?,?,?)",
                    listOf(SqlValue.Text(accountId), SqlValue.Integer(0), SqlValue.Text("测试单位"), SqlValue.Text("now")),
                ),
                SqlCommand(
                    "INSERT INTO dark_forest_account_starter_rewards(account_id,faction,claim_token,claimed_at) VALUES(?,?,?,?)",
                    listOf(SqlValue.Text(accountId), SqlValue.Text("rust"), SqlValue.Text("claim-cn"), SqlValue.Text("now")),
                ),
                SqlCommand(
                    "INSERT INTO dark_forest_settlement_recovery(mutation_key,match_id,account_id,participant_id,payload_json,reason,recorded_at) VALUES(?,?,?,?,?,?,?)",
                    listOf(SqlValue.Text("recovery-cn"), SqlValue.Text("match-cn"), SqlValue.Text(accountId),
                        SqlValue.Text("p0"), SqlValue.Text("{}"), SqlValue.Text("待人工核对"), SqlValue.Text("now")),
                ),
            )
            val accountKey = MutationKey("settlement:account:test")
            assertEquals(StorageWriteState.COMMITTED, database.write(accountKey, accountCommands, signal).state)
            assertEquals(StorageWriteState.ALREADY_COMMITTED, database.write(accountKey, accountCommands, signal).state)
            fun accountRows(sql: String): List<List<SqlValue>> {
                val read = database.read(QuerySpec(sql, listOf(SqlValue.Text(accountId))), signal)
                assertNull(read.failure, sql)
                return requireNotNull(read.rows).rows
            }
            assertEquals(listOf(listOf(SqlValue.Text(accountId), SqlValue.Text("测试玩家"), SqlValue.Integer(60900))),
                accountRows("SELECT account_id,player_name,known_value FROM dark_forest_account_settlements WHERE account_id = ?"))
            assertEquals(listOf(listOf(SqlValue.Integer(60900))),
                accountRows("SELECT balance FROM dark_forest_account_wallets WHERE account_id = ?"))
            assertEquals(listOf(listOf(SqlValue.Text("金条"), SqlValue.Integer(2))),
                accountRows("SELECT display_name,quantity FROM dark_forest_account_warehouse WHERE account_id = ?"))
            assertEquals(listOf(listOf(SqlValue.Integer(0), SqlValue.Text("测试单位"))),
                accountRows("SELECT slot,unit_type FROM dark_forest_account_loadouts WHERE account_id = ?"))
            assertEquals(listOf(listOf(SqlValue.Text("rust"), SqlValue.Text("claim-cn"))),
                accountRows("SELECT faction,claim_token FROM dark_forest_account_starter_rewards WHERE account_id = ?"))
            assertEquals(listOf(listOf(SqlValue.Text("{}"), SqlValue.Text("待人工核对"))),
                accountRows("SELECT payload_json,reason FROM dark_forest_settlement_recovery WHERE account_id = ?"))
            assertEquals(StorageFailure.INVALID_ARGUMENT,
                database.write(MutationKey("duplicate-account-wallet"), listOf(accountCommands[1]), signal).failure)
            // A reconnect gets a new participant id but must not create a second settlement for the account.
            val reconnect = accountInsert.copy(bindings = accountInsert.bindings.toMutableList().apply {
                this[5] = SqlValue.Text("p1")
            })
            assertEquals(StorageFailure.INVALID_ARGUMENT,
                database.write(MutationKey("duplicate-account-settlement"), listOf(reconnect), signal).failure)
            val otherAccount = accountInsert.copy(bindings = accountInsert.bindings.toMutableList().apply {
                this[6] = SqlValue.Text("14fbf62f-0856-4b33-b704-7c5e4a457ae2")
            })
            assertEquals(StorageWriteState.COMMITTED,
                database.write(MutationKey("other-account-settlement"), listOf(otherAccount), signal).state)
            assertEquals(1, accountRows("SELECT account_id FROM dark_forest_account_settlements WHERE account_id = ?").size)
            val legacy = database.read(QuerySpec("SELECT player_id,player_name,known_value FROM dark_forest_settlements"), signal)
            assertNull(legacy.failure)
            assertEquals(listOf(listOf(SqlValue.Text("player-cn"), SqlValue.Text("测试玩家"), SqlValue.Integer(60900))),
                legacy.rows!!.rows)

            // Check every packaged migration and checksum, rather than assuming the old four-step schema.
            val backup = backend.backup(descriptor.id, "packaged-schema")
            DriverManager.getConnection("jdbc:sqlite:$backup").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT version,checksum FROM __tserver_host_schema ORDER BY version").use { result ->
                        val applied = buildMap<Int, String> { while (result.next()) put(result.getInt(1), result.getString(2)) }
                        assertEquals(expectedMigrations, applied)
                    }
                }
            }
        } finally { backend.close() }
    }

    /**
     * This is a schema integration fixture, not an executable plugin/API compatibility test.
     * Read the exact requested JAR, preserving manifest/SQL bytes and checksums; never load its classes
     * or rewrite its API declaration. A separate minimal current-SDK descriptor owns those resources.
     */
    private fun packagedDarkForestSchema(root: Path): Pair<PluginDescriptor, Map<Int, String>> {
        val configured = System.getProperty("externalPluginJar", "")
        require(configured.isNotBlank()) { "externalPluginJar is required; run externalPluginCompatibilityTest with explicit inputs" }
        val expectedSha256 = System.getProperty("externalPluginSha256", "")
        require(expectedSha256.matches(Regex("[0-9a-fA-F]{64}"))) { "externalPluginSha256 must contain exactly 64 hexadecimal characters" }
        val plugin = Path.of(configured)
        require(Files.isRegularFile(plugin)) { "External plugin JAR is not a regular file: $plugin" }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(plugin).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha256.lowercase(), actualSha256, "External plugin JAR SHA-256: $plugin")
        val resources = linkedMapOf<String, ByteArray>()
        val expectedMigrations = linkedMapOf<Int, String>()
        val migrationsPath = JarFile(plugin.toFile()).use { source ->
            fun read(path: String): ByteArray {
                val entry = requireNotNull(source.getJarEntry(path)) { "Packaged schema resource missing: $path in $plugin" }
                return source.getInputStream(entry).use { it.readBytes() }
            }
            fun properties(bytes: ByteArray) = Properties().apply {
                bytes.inputStream().reader(Charsets.UTF_8).use { load(it) }
            }
            val pluginManifest = properties(read("tserver-plugin.properties"))
            assertEquals("dark-forest-extraction", pluginManifest.getProperty("id"))
            assertEquals("dark-forest-extraction", pluginManifest.getProperty("storage.namespace"))
            val migrationsPath = requireNotNull(pluginManifest.getProperty("storage.migrations"))
            val manifestBytes = read(migrationsPath)
            val manifest = properties(manifestBytes)
            val version = requireNotNull(manifest.getProperty("version")?.toIntOrNull()) { "Missing packaged migration version" }
            assertTrue(version in 5..100, "Packaged schema must include authenticated account migration 5, got $version")
            val expectedKeys = buildSet {
                add("version")
                (1..version).forEach { add("$it.path"); add("$it.sha256") }
            }
            assertEquals(expectedKeys, manifest.stringPropertyNames(), "Packaged migration manifest must be contiguous")
            resources[migrationsPath] = manifestBytes
            (1..version).forEach { index ->
                val path = requireNotNull(manifest.getProperty("$index.path"))
                val bytes = read(path)
                val checksum = requireNotNull(manifest.getProperty("$index.sha256"))
                val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                assertEquals(checksum, actual, "Packaged migration checksum: $path")
                check(resources.put(path, bytes) == null) { "Duplicate packaged migration path: $path" }
                expectedMigrations[index] = checksum
            }
            migrationsPath
        }
        val directory = Files.createDirectories(root.resolve("schema-only-plugins"))
        val fixture = directory.resolve("dark-forest-schema.jar")
        val descriptorBytes = (
            "id=dark-forest-extraction\nname=Dark forest schema fixture\nversion=1\nauthor=Tests\n" +
                "api-version=" + tserver.api.PluginApiLevel.CURRENT + "\n" +
                "main=example.SchemaOnlyPlugin\n" +
                "storage.namespace=dark-forest-extraction\nstorage.migrations=$migrationsPath\n"
            ).toByteArray(Charsets.UTF_8)
        check(resources.put("tserver-plugin.properties", descriptorBytes) == null)
        JarOutputStream(Files.newOutputStream(fixture)).use { output ->
            resources.forEach { (path, bytes) ->
                output.putNextEntry(JarEntry(path))
                output.write(bytes)
                output.closeEntry()
            }
        }
        val catalog = PluginCatalog.scan(directory)
        assertEquals(1, catalog.descriptors.size, "Schema fixture rejected: " + catalog.diagnostics.snapshot())
        return catalog.descriptors.single() to expectedMigrations
    }

}
