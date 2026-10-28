import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

public final class SearchWithdrawMigrationPreflightTest {
    private static int passed;
    private static int skipped;

    public static void main(String[] args) throws Exception {
        run("valid TSW6 and journals pass without source writes", () -> {
            Path root = fixtureRoot();
            try {
                writeAccount(root, tsw6(validAccount("uuid-alpha", "alice", "AlicePerson", 0)));
                Path active = writeJournal(root, false, "match-active",
                    "member-person", "pass-secret-should-not-leak");
                Path archive = writeJournal(root, true, "match-archive",
                    "archive-person", "another-secret");
                Map<String, String> before = snapshot(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertStructureCheckPassed(report);
                assertEquals(1, report.accountCount);
                assertEquals(1, report.activeJournalFiles);
                assertEquals(1, report.archiveJournalFiles);
                assertEquals(3, report.manifest.size());
                assertManifest(root, report, active);
                assertManifest(root, report, archive);
                Map<String, String> after = snapshot(root);
                assertEquals(before, after);
                String json = report.toJson();
                assertFalse(json.contains("AlicePerson"));
                assertFalse(json.contains("alice"));
                assertFalse(json.contains("member-person"));
                assertFalse(json.contains("pass-secret-should-not-leak"));
                assertFalse(json.contains("\"status\": \"PASS\""));
                if (!json.contains("\"migrationGate\": \"NOT_EVALUATED\"")
                    || !json.contains("\"reconciliation\": \"NOT_COMPLETED\"")) {
                    throw new AssertionError("Report incorrectly implied migration readiness.");
                }
            } finally {
                deleteTree(root);
            }
        });

        run("TSW6 count mismatch fails closed", () -> {
            withRoot(root -> {
                String valid = tsw6(validAccount("uuid-one", "alice", "Alice", 0));
                String bad = valid.replaceFirst("END\\t1\\t", "END\t2\t");
                writeAccount(root, bad);
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_TSW6_COUNT_MISMATCH");
            });
        });

        run("TSW6 length mismatch fails closed", () -> {
            withRoot(root -> {
                String valid = tsw6(validAccount("uuid-one", "alice", "Alice", 0));
                int marker = valid.lastIndexOf("END\t1\t");
                int lengthStart = marker + "END\t1\t".length();
                int lengthEnd = valid.indexOf('\t', lengthStart);
                String bad = valid.substring(0, lengthStart) + "999"
                    + valid.substring(lengthEnd);
                writeAccount(root, bad);
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_TSW6_LENGTH_MISMATCH");
            });
        });

        run("TSW6 digest mismatch fails closed", () -> {
            withRoot(root -> {
                String valid = tsw6(validAccount("uuid-one", "alice", "Alice", 0));
                char last = valid.charAt(valid.length() - 2);
                char replacement = last == '0' ? '1' : '0';
                String bad = valid.substring(0, valid.length() - 2)
                    + replacement + valid.substring(valid.length() - 1);
                writeAccount(root, bad);
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_TSW6_SHA_MISMATCH");
            });
        });

        run("invalid account UTF-8 fails closed", () -> {
            withRoot(root -> {
                Files.write(accountPath(root),
                    new byte[] {'T', 'S', 'W', '6', '\n', (byte) 0xc3, 0x28, '\n'});
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_UTF8_INVALID");
            });
        });

        run("legacy TSW4 with one non-empty account passes", () -> {
            withRoot(root -> {
                String[] fields = validAccount("uuid-old", "olduser", "OldPerson", 0);
                List<String> older = new ArrayList<>();
                for (int i = 0; i < 22; i++) {
                    older.add(fields[i]);
                }
                writeAccount(root, "TSW4\n" + String.join("\t", older) + "\n");
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertStructureCheckPassed(report);
                assertEquals("TSW4", report.accountFormat);
                assertEquals(1, report.accountCount);
            });
        });

        run("legacy TSW header without an account fails closed", () -> {
            withRoot(root -> {
                writeAccount(root, "TSW4\n");
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_LEGACY_EMPTY");
            });
        });

        run("legacy account column mismatch fails closed", () -> {
            withRoot(root -> {
                writeAccount(root, "TSW2\nonly\ttwo\n");
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_COLUMN_COUNT");
            });
        });

        run("duplicate account UUID and username keys fail closed", () -> {
            withRoot(root -> {
                String first = String.join("\t",
                    validAccount("uuid-duplicate", "alice", "Alice", 0));
                String second = String.join("\t",
                    validAccount("uuid-duplicate", "alice", "AliceTwo", 0));
                writeAccount(root, tsw6Rows(List.of(first, second)));
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_DUPLICATE_UUID");
                assertIssue(report, "ACCOUNT_DUPLICATE_USERNAME");
            });
        });

        run("duplicate ledger summary keys fail closed", () -> {
            withRoot(root -> {
                String key = "0123456789ABCDEF";
                String ledger = key + "C01" + "00," + key + "C01" + "00";
                String[] fields = validAccount("uuid-ledger", "ledger", "LedgerPerson", 0);
                fields[22] = ledger;
                writeAccount(root, tsw6(fields));
                touchJournalDirectories(root);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_LEDGER_DUPLICATE_KEY");
            });
        });

        run("journal properties support JDK escaping and Unicode", () -> {
            withRoot(root -> {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                touchJournalDirectories(root);
                String key = "match key=colon:slash\\unicode-\u4e2d";
                Properties properties = journalProperties(key, "member name", "participant");
                Path file = journalPath(root, key, false);
                Files.createDirectories(file.getParent());
                try (StringWriter writer = new StringWriter()) {
                    properties.store(writer, null);
                    Files.writeString(file, writer.toString(), StandardCharsets.UTF_8);
                }
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertStructureCheckPassed(report);
            });
        });

        run("oversized account is rejected without hashing to EOF", () -> {
            withRoot(root -> {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                try (RandomAccessFile file = new RandomAccessFile(accountPath(root).toFile(), "rw")) {
                    file.setLength(16L * 1024L * 1024L + 1L);
                }
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "SOURCE_TOO_LARGE");
                assertEquals(0, report.manifest.size());
                if (!report.manifestIncomplete) {
                    throw new AssertionError("Oversized source must mark the manifest incomplete.");
                }
            });
        });

        run("delimiter flood is rejected with bounded splitting", () -> {
            withRoot(root -> {
                writeAccount(root, "TSW6\nEND" + "\t".repeat(200_000) + "\n");
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_TSW6_TRAILER_INVALID");
                assertEquals(1, report.manifest.size());
            });
        });

        run("invalid UTF-8 inside base64 account field fails closed", () -> {
            withRoot(root -> {
                String[] fields = validAccount("uuid-one", "alice", "Alice", 0);
                fields[0] = encodeBytes(new byte[] {(byte) 0xc3, 0x28});
                writeAccount(root, tsw6(fields));
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_FIELD_UTF8_INVALID");
            });
        });

        run("empty ledger validates legacy charge state", () -> {
            withRoot(root -> {
                String[] fields = validAccount("uuid-one", "alice", "Alice", 0);
                fields[16] = encodeText("legacy-match");
                fields[17] = "1";
                fields[18] = encodeText("BROKEN");
                fields[22] = "";
                writeAccount(root, tsw6(fields));
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "ACCOUNT_LEGACY_CHARGE_STATE_INVALID");
            });
        });

        run("pending above coin ceiling is not structurally rejected", () -> {
            withRoot(root -> {
                String[] fields = validAccount("uuid-one", "alice", "Alice", 0);
                fields[5] = "1000000000001";
                writeAccount(root, tsw6(fields));
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertStructureCheckPassed(report);
            });
        });

        run("journal filename and key mismatch fails closed", () -> {
            withRoot(root -> {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                touchJournalDirectories(root);
                Path wrong = journalRoot(root).resolve("wrong.properties");
                storeJournal(wrong, journalProperties("different-key", "member", "participant"));
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "JOURNAL_FILENAME_MISMATCH");
            });
        });

        run("duplicate journal key across active and archive fails closed", () -> {
            withRoot(root -> {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                touchJournalDirectories(root);
                Path active = journalPath(root, "same-key", false);
                Path archive = journalPath(root, "same-key", true);
                Properties properties = journalProperties("same-key", "member", "participant");
                storeJournal(active, properties);
                storeJournal(archive, properties);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "JOURNAL_DUPLICATE_KEY");
            });
        });

        run("duplicate journal property fails closed", () -> {
            withRoot(root -> {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                touchJournalDirectories(root);
                Path file = journalPath(root, "duplicate-property", false);
                String content = "version=1\nversion=1\n";
                Files.createDirectories(file.getParent());
                Files.writeString(file, content, StandardCharsets.UTF_8);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "JOURNAL_DUPLICATE_PROPERTY");
            });
        });

        run("journal duplicate member fails closed", () -> {
            withRoot(root -> {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                touchJournalDirectories(root);
                Path file = journalPath(root, "duplicate-member", false);
                Properties properties = journalProperties("duplicate-member", "member", "participant");
                properties.setProperty("count", "2");
                copyMember(properties, 0, 1);
                storeJournal(file, properties);
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "JOURNAL_DUPLICATE_MEMBER");
            });
        });

        run("invalid journal UTF-8 fails closed", () -> {
            withRoot(root -> {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                touchJournalDirectories(root);
                Path file =
                    journalRoot(root).resolve(hash("utf8-bad") + ".properties");
                Files.write(file, new byte[] {'v', 'e', 'r', (byte) 0xc3, 0x28});
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "JOURNAL_UTF8_INVALID");
            });
        });

        run("symlinked account source is rejected when the platform permits links", () -> {
            Path root = fixtureRoot();
            Path outside = Files.createTempFile("tsw-preflight-outside-", ".state");
            try {
                writeAccount(root, tsw6(validAccount("uuid-one", "alice", "Alice", 0)));
                touchJournalDirectories(root);
                Files.delete(accountPath(root));
                try {
                    Files.createSymbolicLink(accountPath(root), outside);
                } catch (UnsupportedOperationException | IOException error) {
                    skipped++;
                    return;
                }
                SearchWithdrawMigrationPreflight.Report report =
                    SearchWithdrawMigrationPreflight.inspect(root);
                assertIssue(report, "SOURCE_SYMLINK");
            } finally {
                deleteTree(root);
                Files.deleteIfExists(outside);
            }
        });

        if (passed == 0 && skipped == 0) {
            throw new AssertionError("No preflight tests ran.");
        }
        System.out.printf(
            "Search-withdraw preflight tests passed: %d passed, %d skipped.%n",
            passed,
            skipped
        );
    }

    private static void run(String name, CheckedRunnable test) throws Exception {
        try {
            test.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable error) {
            System.err.println("FAIL " + name);
            throw error;
        }
    }

    private static void withRoot(RootTest test) throws Exception {
        Path root = fixtureRoot();
        try {
            test.run(root);
        } finally {
            deleteTree(root);
        }
    }

    private static Path fixtureRoot() throws IOException {
        Path root = Files.createTempDirectory("tsw-preflight-test-fixture-");
        touchJournalDirectories(root);
        return root;
    }

    private static void touchJournalDirectories(Path root) throws IOException {
        Files.createDirectories(accountPath(root).getParent());
        Files.createDirectories(journalRoot(root).resolve("archive"));
    }

    private static Path accountPath(Path root) {
        return root.resolve("plugins/.tserver-search-withdraw/accounts.state");
    }

    private static Path journalRoot(Path root) {
        return root.resolve("plugins/tserver-search-withdraw/settlement-journal");
    }

    private static void writeAccount(Path root, String content) throws IOException {
        Files.createDirectories(accountPath(root).getParent());
        Files.writeString(accountPath(root), content, StandardCharsets.UTF_8);
    }

    private static String[] validAccount(
        String uuid,
        String username,
        String displayName,
        int rank
    ) {
        return new String[] {
            encodeText(uuid),
            encodeText(username),
            encodeText(displayName),
            Integer.toString(rank),
            "10",
            "0",
            "0",
            "3",
            encodeBytes(new byte[16]),
            encodeBytes(new byte[32]),
            "",
            "",
            "",
            "",
            "",
            "-1",
            "",
            "0",
            "",
            "",
            "",
            "0",
            ""
        };
    }

    private static String tsw6(String[] fields) {
        return tsw6Rows(List.of(String.join("\t", fields)));
    }

    private static String tsw6Rows(List<String> rows) {
        StringBuilder payload = new StringBuilder("TSW6\n");
        for (String row : rows) {
            payload.append(row).append('\n');
        }
        byte[] payloadBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        String metadata = "END\t" + rows.size() + "\t" + payloadBytes.length;
        MessageDigest digest = sha256();
        digest.update(payloadBytes);
        digest.update(metadata.getBytes(StandardCharsets.UTF_8));
        return payload.append(metadata).append('\t')
            .append(hex(digest.digest())).append('\n').toString();
    }

    private static Path writeJournal(
        Path root,
        boolean archive,
        String key,
        String memberName,
        String unusedSecret
    ) throws IOException {
        Path file = journalPath(root, key, archive);
        Properties properties = journalProperties(key, memberName, "participant-" + unusedSecret);
        storeJournal(file, properties);
        return file;
    }

    private static Properties journalProperties(String key, String memberName, String participant) {
        Properties properties = new Properties();
        properties.setProperty("version", "1");
        properties.setProperty("key", key);
        properties.setProperty("state", "PREPARED");
        properties.setProperty("reason", "");
        properties.setProperty("count", "1");
        properties.setProperty("0.username", "journal-user");
        properties.setProperty("0.participant", participant);
        properties.setProperty("0.slot", "1");
        properties.setProperty("0.name", memberName);
        properties.setProperty("0.reward", "2");
        properties.setProperty("0.won", "true");
        return properties;
    }

    private static void copyMember(Properties properties, int from, int to) {
        properties.setProperty(to + ".username", properties.getProperty(from + ".username"));
        properties.setProperty(to + ".participant",
            properties.getProperty(from + ".participant", ""));
        properties.setProperty(to + ".slot", properties.getProperty(from + ".slot", "0"));
        properties.setProperty(to + ".name", properties.getProperty(from + ".name", ""));
        properties.setProperty(to + ".reward", properties.getProperty(from + ".reward", "0"));
        properties.setProperty(to + ".won", properties.getProperty(from + ".won", "false"));
    }

    private static Path journalPath(Path root, String key, boolean archive) {
        String hash = hash(key);
        return archive
            ? journalRoot(root).resolve("archive").resolve(hash.substring(0, 2))
                .resolve(hash + ".properties")
            : journalRoot(root).resolve(hash + ".properties");
    }

    private static void storeJournal(Path file, Properties properties) throws IOException {
        Files.createDirectories(file.getParent());
        try (StringWriter writer = new StringWriter()) {
            properties.store(writer, null);
            Files.writeString(file, writer.toString(), StandardCharsets.UTF_8);
        }
    }

    private static void assertStructureCheckPassed(
        SearchWithdrawMigrationPreflight.Report report
    ) {
        if (report.errorCount() != 0) {
            throw new AssertionError(
                "Expected a structurally valid source but got:\n" + report.toJson()
            );
        }
        if (!report.toJson().contains("\"status\": \"STRUCTURE_CHECK_PASSED\"")) {
            throw new AssertionError("Report did not declare a structure check pass.");
        }
    }

    private static void assertIssue(SearchWithdrawMigrationPreflight.Report report, String code) {
        for (SearchWithdrawMigrationPreflight.Issue issue : report.issues) {
            if (code.equals(issue.code)) {
                return;
            }
        }
        throw new AssertionError("Missing issue " + code + " in:\n" + report.toJson());
    }

    private static void assertManifest(
        Path root,
        SearchWithdrawMigrationPreflight.Report report,
        Path file
    ) throws IOException {
        String relative = root.toAbsolutePath().normalize()
            .relativize(file.toAbsolutePath().normalize())
            .toString().replace('\\', '/');
        byte[] bytes = Files.readAllBytes(file);
        for (SearchWithdrawMigrationPreflight.ManifestEntry entry : report.manifest) {
            if (relative.equals(entry.path())) {
                assertEquals((long) bytes.length, entry.bytes());
                assertEquals(hex(sha256().digest(bytes)), entry.sha256());
                return;
            }
        }
        throw new AssertionError("Manifest entry missing for " + relative);
    }

    private static Map<String, String> snapshot(Path root) throws IOException {
        Map<String, String> files = new TreeMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                throws IOException {
                String relative = root.relativize(file).toString().replace('\\', '/');
                files.put(relative, attributes.size() + ":" + hex(
                    sha256().digest(Files.readAllBytes(file))));
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    private static void deleteTree(Path root) throws IOException {
        Path absolute = root.toAbsolutePath().normalize();
        if (!absolute.startsWith(Path.of(System.getProperty("java.io.tmpdir"))
            .toAbsolutePath().normalize())) {
            throw new IOException("Refusing to delete a non-temporary test directory.");
        }
        Files.walkFileTree(absolute, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException error)
                throws IOException {
                if (error != null) {
                    throw error;
                }
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String encodeText(String value) {
        return encodeBytes(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String encodeBytes(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String hash(String value) {
        return hex(sha256().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static String hex(byte[] bytes) {
        char[] output = new char[bytes.length * 2];
        char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            output[i * 2] = hex[value >>> 4];
            output[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(output);
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + " but got " + actual);
        }
    }

    private static void assertFalse(boolean value) {
        if (value) {
            throw new AssertionError("Expected false.");
        }
    }

    @FunctionalInterface
    private interface CheckedRunnable {
        void run() throws Exception;
    }

    @FunctionalInterface
    private interface RootTest {
        void run(Path root) throws Exception;
    }

    private SearchWithdrawMigrationPreflightTest() {}
}
