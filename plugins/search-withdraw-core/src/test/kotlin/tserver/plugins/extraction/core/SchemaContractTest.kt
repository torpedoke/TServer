package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class SchemaContractTest {
    private val sql = requireNotNull(javaClass.getResource("/storage/migrations/001_core.sql"))
        .readText()
        .replace(Regex("\\s+"), " ")
    private val authSql = requireNotNull(javaClass.getResource("/storage/migrations/002_auth_economy.sql"))
        .readText()
        .replace(Regex("\\s+"), " ")
    private val manifest = requireNotNull(javaClass.getResource("/storage/migrations.properties"))
        .readText()

    @Test
    fun `account identity version and amount bounds are declared`() {
        assertTrue(sql.contains("UNIQUE(identity_key)"))
        assertTrue(sql.contains("UNIQUE(alias)"))
        assertTrue(sql.contains("version INTEGER NOT NULL"))
        assertTrue(sql.contains("CHECK(version BETWEEN 0 AND 9223372036854775807)"))
        assertTrue(sql.contains("CHECK(coins BETWEEN 0 AND rank_capacity)"))
        assertTrue(sql.contains("CHECK(rank_capacity = CASE rank_index"))
        assertTrue(sql.contains("CHECK(match_spend BETWEEN 0 AND 10)"))
        assertTrue(sql.contains("CHECK(pending BETWEEN 0 AND 9223372036854775807)"))
        assertTrue(sql.contains("CHECK(pending_cap BETWEEN 0 AND 1000000000000)"))
    }

    @Test
    fun `settlement members attempts and ledger prevent duplicate effects`() {
        assertTrue(sql.contains("PRIMARY KEY(match_key, participant_id)"))
        assertTrue(sql.contains("UNIQUE(match_key, account_id)"))
        assertTrue(sql.contains("UNIQUE(mutation_key)"))
        assertTrue(sql.contains("PRIMARY KEY(account_id, match_key, operation)"))
        assertTrue(sql.contains("CHECK(operation IN ('CHARGE', 'REFUND', 'REWARD', 'WIN'))"))
        assertTrue(sql.contains("UNIQUE(match_key, participant_id, account_id)"))
        assertTrue(
            sql.contains(
                "FOREIGN KEY(match_key, participant_id, account_id) " +
                    "REFERENCES settlement_members(match_key, participant_id, account_id)",
            ),
        )
    }

    @Test
    fun `attempt payload and settlement facts are constrained`() {
        assertTrue(sql.contains("request_payload BLOB NOT NULL"))
        assertTrue(sql.contains("CHECK(length(request_payload) = request_byte_count)"))
        assertTrue(sql.contains("CHECK(length(fact_digest) = 64)"))
        assertTrue(
            sql.contains(
                "FOREIGN KEY(match_key, fact_digest) " +
                    "REFERENCES settlements(match_key, fact_digest)",
            ),
        )
    }

    @Test
    fun `auth economy migration is declared in manifest and keeps account and ledger guards`() {
        assertTrue(manifest.contains("version=2"))
        assertTrue(manifest.contains("2.path=storage/migrations/002_auth_economy.sql"))
        assertTrue(authSql.contains("CREATE TABLE account_state_v2"))
        assertTrue(authSql.contains("INSERT INTO account_state_v2("))
        assertTrue(authSql.contains("FROM accounts"))
        assertTrue(authSql.contains("FOREIGN KEY(account_id) REFERENCES accounts(account_id)"))
        assertTrue(authSql.contains("CREATE TABLE account_operations"))
        assertTrue(authSql.contains("FOREIGN KEY(account_id, operation_key) REFERENCES account_operations(account_id, operation_key)"))
        assertTrue(authSql.contains("UNIQUE(account_id, match_key, operation)"))
        assertTrue(authSql.contains("CHECK(amount BETWEEN 0 AND 10)"))
    }

    @Test
    fun `manifest checksums match both migration files`() {
        val one = requireNotNull(javaClass.getResource("/storage/migrations/001_core.sql")).readBytes()
        val two = requireNotNull(javaClass.getResource("/storage/migrations/002_auth_economy.sql")).readBytes()
        assertTrue(manifest.contains("1.sha256=${sha256(one)}"))
        assertTrue(manifest.contains("2.sha256=${sha256(two)}"))
    }

    @Test
    fun `v1 settlement member facts are tied to settlement and ledger identity`() {
        assertTrue(
            sql.contains(
                "FOREIGN KEY(match_key, participant_id, account_id) " +
                    "REFERENCES settlement_members(match_key, participant_id, account_id)",
            ),
        )
        assertTrue(
            sql.contains(
                "FOREIGN KEY(match_key, fact_digest) " +
                    "REFERENCES settlements(match_key, fact_digest)",
            ),
        )
        assertTrue(sql.contains("UNIQUE(match_key, participant_id, account_id)"))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
