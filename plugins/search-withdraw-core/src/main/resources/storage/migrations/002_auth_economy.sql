-- Prototype schema v2. A database created from a different prototype checksum
-- must be isolated and rebuilt by an operator; this migration never rewrites v1.
CREATE TABLE core_config (
    id INTEGER PRIMARY KEY NOT NULL,
    config_version INTEGER NOT NULL,
    config_digest TEXT NOT NULL,
    config_payload BLOB NOT NULL,
    config_byte_count INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    UNIQUE(config_digest),
    CHECK(id = 1),
    CHECK(config_version >= 1),
    CHECK(length(config_digest) = 64),
    CHECK(config_byte_count BETWEEN 1 AND 1048576),
    CHECK(length(config_payload) = config_byte_count)
);

CREATE TABLE rank_policy (
    rank_index INTEGER PRIMARY KEY NOT NULL,
    name TEXT NOT NULL,
    capacity INTEGER NOT NULL,
    wins_required INTEGER NOT NULL,
    config_digest TEXT NOT NULL,
    CHECK(rank_index BETWEEN 0 AND 15),
    CHECK(length(name) BETWEEN 1 AND 16),
    CHECK(capacity BETWEEN 0 AND 1000000000000),
    CHECK(wins_required BETWEEN 0 AND 1000)
);

CREATE TABLE account_state_v2 (
    account_id TEXT PRIMARY KEY NOT NULL,
    rank_index INTEGER NOT NULL,
    coins INTEGER NOT NULL,
    pending INTEGER NOT NULL,
    wins_in_rank INTEGER NOT NULL,
    match_spend INTEGER NOT NULL,
    version INTEGER NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    FOREIGN KEY(account_id) REFERENCES accounts(account_id) ON DELETE RESTRICT,
    CHECK(rank_index BETWEEN 0 AND 15),
    CHECK(coins BETWEEN 0 AND 1000000000000),
    CHECK(pending BETWEEN 0 AND 9223372036854775807),
    CHECK(wins_in_rank BETWEEN 0 AND 1000000),
    CHECK(match_spend BETWEEN 0 AND 10),
    CHECK(version BETWEEN 0 AND 9223372036854775807),
    CHECK(updated_at >= created_at)
);

INSERT INTO account_state_v2(
    account_id, rank_index, coins, pending, wins_in_rank,
    match_spend, version, created_at, updated_at
)
SELECT account_id, rank_index, coins, pending, wins_in_rank,
       match_spend, version, created_at, updated_at
FROM accounts;

-- Intentionally no account FK: this table's PREPARED intent is written before a
-- brand-new REGISTER account row exists. Destroying that proof to add a FK would
-- make unknown-outcome recovery less reliable.
CREATE TABLE account_operations (
    operation_key TEXT PRIMARY KEY NOT NULL,
    account_id TEXT NOT NULL,
    operation TEXT NOT NULL,
    parameter_digest TEXT NOT NULL,
    request_fingerprint TEXT NOT NULL,
    request_payload BLOB NOT NULL,
    request_byte_count INTEGER NOT NULL,
    state TEXT NOT NULL,
    result_amount INTEGER NOT NULL,
    result_state TEXT NOT NULL,
    result_detail TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    UNIQUE(account_id, operation_key),
    CHECK(length(operation_key) BETWEEN 16 AND 128),
    CHECK(length(account_id) BETWEEN 1 AND 128),
    CHECK(operation IN ('REGISTER', 'SETTLE_PENDING', 'CHARGE', 'REFUND')),
    CHECK(length(parameter_digest) = 64),
    CHECK(length(request_fingerprint) = 64),
    CHECK(request_byte_count BETWEEN 1 AND 1048576),
    CHECK(length(request_payload) = request_byte_count),
    CHECK(state IN ('PREPARED', 'APPLIED', 'FAILED', 'UNKNOWN', 'REVIEW')),
    CHECK(result_amount BETWEEN 0 AND 9223372036854775807),
    CHECK(length(result_state) <= 64),
    CHECK(length(result_detail) <= 1024),
    CHECK(created_at >= 0),
    CHECK(updated_at >= created_at)
);

CREATE TABLE account_ledger_v2 (
    account_id TEXT NOT NULL,
    operation_key TEXT NOT NULL,
    operation TEXT NOT NULL,
    match_key TEXT NOT NULL,
    amount INTEGER NOT NULL,
    parameter_digest TEXT NOT NULL,
    state TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY(account_id, operation_key, operation),
    UNIQUE(account_id, match_key, operation),
    FOREIGN KEY(account_id, operation_key)
        REFERENCES account_operations(account_id, operation_key) ON DELETE RESTRICT,
    CHECK(length(account_id) BETWEEN 1 AND 128),
    CHECK(length(operation_key) BETWEEN 16 AND 128),
    CHECK(operation IN ('CHARGE', 'REFUND')),
    CHECK(length(match_key) BETWEEN 1 AND 256),
    CHECK(amount BETWEEN 0 AND 10),
    CHECK(length(parameter_digest) = 64),
    CHECK(state IN ('CHARGED', 'INSUFFICIENT', 'REFUNDED')),
    CHECK(created_at >= 0)
);

CREATE INDEX account_operations_state_idx ON account_operations(state, updated_at);
CREATE INDEX account_ledger_v2_match_idx ON account_ledger_v2(account_id, match_key, operation);
