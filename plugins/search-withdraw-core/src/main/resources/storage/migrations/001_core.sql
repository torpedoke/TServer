CREATE TABLE accounts (
    account_id TEXT PRIMARY KEY NOT NULL,
    identity_key TEXT NOT NULL,
    alias TEXT NOT NULL,
    display_name TEXT NOT NULL,
    credential_salt BLOB NOT NULL,
    credential_hash BLOB NOT NULL,
    credential_iterations INTEGER NOT NULL,
    rank_index INTEGER NOT NULL,
    rank_capacity INTEGER NOT NULL,
    coins INTEGER NOT NULL,
    pending INTEGER NOT NULL,
    pending_cap INTEGER NOT NULL,
    wins_in_rank INTEGER NOT NULL,
    match_spend INTEGER NOT NULL,
    web_auth_until INTEGER NOT NULL,
    version INTEGER NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    UNIQUE(identity_key),
    UNIQUE(alias),
    CHECK(length(account_id) BETWEEN 1 AND 128),
    CHECK(length(identity_key) BETWEEN 1 AND 128),
    CHECK(length(alias) BETWEEN 3 AND 24),
    CHECK(alias NOT GLOB '*[^a-z0-9_]*'),
    CHECK(length(display_name) BETWEEN 1 AND 32),
    CHECK(credential_iterations BETWEEN 0 AND 10000000),
    CHECK(rank_index BETWEEN 0 AND 9),
    CHECK(rank_capacity = CASE rank_index
        WHEN 0 THEN 3
        WHEN 1 THEN 10
        WHEN 2 THEN 15
        WHEN 3 THEN 20
        WHEN 4 THEN 30
        WHEN 5 THEN 40
        WHEN 6 THEN 50
        WHEN 7 THEN 64
        WHEN 8 THEN 100
        WHEN 9 THEN 200
        ELSE -1
    END),
    CHECK(rank_capacity BETWEEN 0 AND 1000000000000),
    CHECK(coins BETWEEN 0 AND rank_capacity),
    CHECK(pending BETWEEN 0 AND 9223372036854775807),
    CHECK(pending_cap BETWEEN 0 AND 1000000000000),
    CHECK(wins_in_rank BETWEEN 0 AND 1000000),
    CHECK(match_spend BETWEEN 0 AND 10),
    CHECK(web_auth_until BETWEEN 0 AND 9223372036854775807),
    CHECK(version BETWEEN 0 AND 9223372036854775807),
    CHECK(updated_at >= created_at)
);

CREATE TABLE settlements (
    match_key TEXT PRIMARY KEY NOT NULL,
    state TEXT NOT NULL,
    rule_version INTEGER NOT NULL,
    fact_digest TEXT NOT NULL,
    member_count INTEGER NOT NULL,
    prepared_at INTEGER NOT NULL,
    completed_at INTEGER,
    updated_at INTEGER NOT NULL,
    reason TEXT NOT NULL,
    UNIQUE(match_key, fact_digest),
    CHECK(length(match_key) BETWEEN 1 AND 256),
    CHECK(length(fact_digest) = 64),
    CHECK(member_count BETWEEN 1 AND 32),
    CHECK(rule_version BETWEEN 1 AND 1000000),
    CHECK(prepared_at >= 0),
    CHECK(state IN ('OPEN', 'PREPARED', 'COMPLETE', 'REVIEW')),
    CHECK((state = 'COMPLETE' AND completed_at IS NOT NULL) OR
          (state <> 'COMPLETE' AND completed_at IS NULL)),
    CHECK(updated_at >= prepared_at),
    CHECK(length(reason) <= 1024)
);

CREATE TABLE settlement_members (
    match_key TEXT NOT NULL,
    participant_id TEXT NOT NULL,
    account_id TEXT NOT NULL,
    slot INTEGER NOT NULL,
    won INTEGER NOT NULL,
    mine_key TEXT NOT NULL,
    reward INTEGER NOT NULL,
    fact_digest TEXT NOT NULL,
    PRIMARY KEY(match_key, participant_id),
    UNIQUE(match_key, account_id),
    UNIQUE(match_key, slot),
    FOREIGN KEY(match_key) REFERENCES settlements(match_key) ON DELETE RESTRICT,
    FOREIGN KEY(account_id) REFERENCES accounts(account_id) ON DELETE RESTRICT,
    CHECK(length(participant_id) BETWEEN 1 AND 256),
    CHECK(length(account_id) BETWEEN 1 AND 128),
    CHECK(slot BETWEEN 0 AND 63),
    CHECK(won IN (0, 1)),
    CHECK(length(mine_key) BETWEEN 0 AND 128),
    CHECK(reward BETWEEN 0 AND 1000000000000),
    CHECK(length(fact_digest) = 64),
    UNIQUE(match_key, participant_id, account_id),
    FOREIGN KEY(match_key, fact_digest)
        REFERENCES settlements(match_key, fact_digest) ON DELETE RESTRICT
);

CREATE TABLE settlement_attempts (
    match_key TEXT NOT NULL,
    attempt_no INTEGER NOT NULL,
    mutation_key TEXT NOT NULL,
    request_version INTEGER NOT NULL,
    request_fingerprint TEXT NOT NULL,
    request_payload BLOB NOT NULL,
    request_byte_count INTEGER NOT NULL,
    state TEXT NOT NULL,
    member_count INTEGER NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    last_error TEXT NOT NULL,
    PRIMARY KEY(match_key, attempt_no),
    UNIQUE(mutation_key),
    FOREIGN KEY(match_key) REFERENCES settlements(match_key) ON DELETE RESTRICT,
    CHECK(attempt_no BETWEEN 1 AND 1000000),
    CHECK(length(mutation_key) BETWEEN 1 AND 256),
    CHECK(request_version = 1),
    CHECK(length(request_fingerprint) = 64),
    CHECK(request_byte_count BETWEEN 1 AND 1048576),
    CHECK(length(request_payload) = request_byte_count),
    CHECK(state IN ('PREPARED', 'COMMITTED', 'FAILED', 'UNKNOWN', 'REVIEW')),
    CHECK(member_count BETWEEN 1 AND 32),
    CHECK(created_at >= 0),
    CHECK(updated_at >= created_at),
    CHECK(length(last_error) <= 1024)
);

CREATE TABLE match_ledger (
    account_id TEXT NOT NULL,
    match_key TEXT NOT NULL,
    operation TEXT NOT NULL,
    participant_id TEXT NOT NULL,
    amount INTEGER NOT NULL,
    parameter_digest TEXT NOT NULL,
    state TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY(account_id, match_key, operation),
    FOREIGN KEY(account_id) REFERENCES accounts(account_id) ON DELETE RESTRICT,
    FOREIGN KEY(match_key, participant_id, account_id)
        REFERENCES settlement_members(match_key, participant_id, account_id) ON DELETE RESTRICT,
    CHECK(length(account_id) BETWEEN 1 AND 128),
    CHECK(length(match_key) BETWEEN 1 AND 256),
    CHECK(operation IN ('CHARGE', 'REFUND', 'REWARD', 'WIN')),
    CHECK(length(participant_id) BETWEEN 1 AND 256),
    CHECK(amount BETWEEN 0 AND 1000000000000),
    CHECK(length(parameter_digest) = 64),
    CHECK(state IN ('APPLIED', 'REVERSED')),
    CHECK(created_at >= 0)
);

CREATE INDEX settlements_state_idx ON settlements(state, updated_at);
CREATE INDEX settlement_attempts_state_idx ON settlement_attempts(state, updated_at);
