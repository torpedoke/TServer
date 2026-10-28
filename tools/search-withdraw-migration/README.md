# Search-withdraw migration preflight

This tool is a read-only structural preflight for an old service root. It is
not an importer: it never creates, moves, deletes, locks, or rewrites migration
sources. Results are written only to standard output as JSON.

A structure check without errors is **not** a successful migration gate.
Cross-file account/journal reference checks and account-ledger reconciliation
are not implemented. The report always states
`"migrationGate": "NOT_EVALUATED"` and
`"reconciliation": "NOT_COMPLETED"`.

It inspects these fixed paths under the supplied root:

- `plugins/.tserver-search-withdraw/accounts.state`
- `plugins/tserver-search-withdraw/settlement-journal/*.properties`
- `plugins/tserver-search-withdraw/settlement-journal/archive/**/*.properties`

The report contains a root-relative source manifest with byte length and
SHA-256 for every inspected file. It does not print account identifiers,
display names, passwords, password hashes, journal keys, or member details.

## Checks

- Strict UTF-8 decoding for account data, journal files, and relative paths.
- TSW6 record count, UTF-8 payload byte length, and SHA-256 verification using
  the same two-part digest algorithm as `AccountStore`.
- Exact column counts for TSW1 through TSW5, non-empty legacy account files,
  base64 field decoding, account UUID/username validation, and duplicate UUID
  or username detection.
- Ledger syntax and duplicate ledger-key detection for TSW5/TSW6.
- Empty-ledger legacy charge state validation matching
  `AccountStore.importLegacyLedger()`.
- Journal parsing with this JVM's `java.util.Properties`, matching
  `SettlementJournal` exactly. Required fields, bounds, state values, member
  uniqueness, duplicate properties, and journal keys are validated.
- Journal filenames must be `<sha256(key)>.properties` in the active directory
  or `archive/<first-two-hex>/<sha256(key)>.properties` in the archive.
- Symbolic links, non-regular source files, and paths resolving outside the
  supplied root fail closed. Files that change during reading also fail.
- Oversized files are rejected without reading to EOF. Oversized source
  manifests explicitly report `manifestComplete: false`.

Rank names are not validated because this tool intentionally does not read the
service configuration. Rank index is checked only against the configured format
limit of 16 ranks. The tool checks structural and parser compatibility; it does
not prove business intent, reconcile accounts against journals, or authorize a
migration.

## Required operating conditions

- Stop the old worker before running the tool.
- Enforce an external maintenance lock for the entire run. The tool does not
  create or acquire a data lock and cannot prove exclusive access or a
  point-in-time snapshot.
- Do not run against a live writer. Source attributes are checked before and
  after each file read, but pathname validation and opening still have a
  time-of-check/time-of-use window.
- Filesystem ACLs are not inspected. Windows junction behavior is
  platform-dependent, and hard links cannot be distinguished reliably by this
  tool. None of these are claimed as verified controls.

## Run

Use the absolute Git Bash path on Windows:

```powershell
& 'C:\Program Files\Git\bin\bash.exe' -lc 'cd /d/1Code/RW/TServer && java -Dfile.encoding=UTF-8 tools/search-withdraw-migration/SearchWithdrawMigrationPreflight.java /d/path/to/old-service-root'
```

Exit codes:

- `0`: no structural errors were found; reconciliation is still incomplete and
  the result is not a migration gate
- `1`: one or more structural preflight errors
- `2`: invalid command line or usage

## Self-test

The tests use only the JDK and write fixtures only under the system temporary
directory:

```powershell
& 'C:\Program Files\Git\bin\bash.exe' -lc 'cd /d/1Code/RW/TServer && tools/search-withdraw-migration/run-tests.sh'
```

No Gradle invocation is required or used.
