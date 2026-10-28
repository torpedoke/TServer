import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Read-only preflight for legacy search-withdraw data. This class deliberately
 * has no file-write path and no migration entry point.
 */
public final class SearchWithdrawMigrationPreflight {
    private static final String ACCOUNT_RELATIVE =
        "plugins/.tserver-search-withdraw/accounts.state";
    private static final String JOURNAL_RELATIVE =
        "plugins/tserver-search-withdraw/settlement-journal";

    private static final long MAX_ACCOUNT_BYTES = 16L * 1024L * 1024L;
    private static final long MAX_JOURNAL_BYTES = 1024L * 1024L;
    private static final int MAX_ACCOUNT_RECORDS = 50_000;
    private static final int MAX_JOURNAL_MEMBERS = 256;
    private static final int MAX_JOURNAL_KEY_LENGTH = 1_024;
    private static final int MAX_JOURNAL_REASON_LENGTH = 1_024;
    private static final int MAX_MEMBER_USERNAME_LENGTH = 256;
    private static final int MAX_MEMBER_TEXT_LENGTH = 1_024;
    private static final int LEDGER_MAX_ENTRIES = 128;
    private static final int LEDGER_RECORD_LENGTH = 21;
    private static final long MAX_COINS = 1_000_000_000_000L;
    private static final int HARD_MAX_SPEND = 10;
    private static final int MAX_WINS_IN_RANK = 1_000_000;
    private static final int MAX_RANK_INDEX = 15;
    private static final Pattern USERNAME_PATTERN =
        Pattern.compile("[a-z0-9_]{3,24}");
    private static final Set<String> JOURNAL_STATES =
        Set.of("OPEN", "PREPARED", "COMPLETE", "REVIEW");
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private static final Base64.Encoder URL_ENCODER =
        Base64.getUrlEncoder().withoutPadding();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static void main(String[] args) {
        PrintWriter output = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        if (args.length != 1 || args[0].isBlank() || "--help".equals(args[0])) {
            output.println(usageJson());
            output.flush();
            System.exit(2);
            return;
        }

        Report report;
        try {
            report = inspect(Path.of(args[0]));
        } catch (RuntimeException error) {
            report = new Report();
            report.addIssue(Issue.error(
                "PREFLIGHT_INTERNAL_ERROR",
                "<root>",
                "The preflight stopped before producing trustworthy results."
            ));
        }
        output.println(report.toJson());
        output.flush();
        System.exit(report.errorCount() == 0 ? 0 : 1);
    }

    static Report inspect(Path requestedRoot) {
        Report report = new Report();
        SafeRoot root = validateRoot(requestedRoot, report);
        if (root == null) {
            report.finish();
            return report;
        }
        inspectAccounts(root, report);
        inspectJournals(root, report);
        report.limitations.add(
            "Rank names are not read from search-withdraw.properties; rank indices are " +
                "bounded by the configured maximum of 16 ranks."
        );
        report.limitations.add(
            "Journal parsing uses this JVM's java.util.Properties parser. It validates " +
                "parser compatibility and known SettlementJournal fields, not business intent."
        );
        report.limitations.add(
            "Cross-file account/journal references and account-ledger reconciliation are not " +
                "implemented. A structure check without errors is not a migration gate."
        );
        report.limitations.add(
            "Stop the old worker and enforce an external maintenance lock for the whole check. " +
                "The report does not establish exclusive access or snapshot isolation."
        );
        report.limitations.add(
            "Filesystem ACLs are not verified. Junction handling is platform-dependent, hard " +
                "links are not distinguishable here, and path validation has a TOCTOU window."
        );
        report.finish();
        return report;
    }

    private static SafeRoot validateRoot(Path requestedRoot, Report report) {
        if (requestedRoot == null) {
            report.addIssue(Issue.error("ROOT_MISSING", "<root>", "A service root is required."));
            return null;
        }
        Path absolute = requestedRoot.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attributes =
                Files.readAttributes(absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink()) {
                report.addIssue(Issue.error(
                    "ROOT_SYMLINK",
                    "<root>",
                    "The supplied service root is a symbolic link."
                ));
                return null;
            }
            if (!attributes.isDirectory()) {
                report.addIssue(Issue.error(
                    "ROOT_NOT_DIRECTORY",
                    "<root>",
                    "The supplied service root is not a directory."
                ));
                return null;
            }
            Path real = absolute.toRealPath();
            return new SafeRoot(absolute, real);
        } catch (NoSuchFileException error) {
            report.addIssue(Issue.error(
                "ROOT_NOT_FOUND",
                "<root>",
                "The supplied service root does not exist."
            ));
        } catch (IOException | SecurityException error) {
            report.addIssue(Issue.error(
                "ROOT_UNREADABLE",
                "<root>",
                "The supplied service root cannot be inspected safely."
            ));
        }
        return null;
    }

    private static void inspectAccounts(SafeRoot root, Report report) {
        Path accountFile = resolveRequiredFile(root, ACCOUNT_RELATIVE, report);
        if (accountFile == null) {
            report.manifestIncomplete = true;
            report.addIssue(Issue.error(
                "ACCOUNT_FILE_MISSING",
                ACCOUNT_RELATIVE,
                "The required account state file is missing."
            ));
            return;
        }
        SourceFile source =
            readSourceFile(root, accountFile, ACCOUNT_RELATIVE, MAX_ACCOUNT_BYTES, report);
        if (source == null || source.bytes == null) {
            return;
        }
        report.accountPresent = true;

        String text = decodeUtf8(source.bytes);
        if (text == null) {
            report.addIssue(Issue.error(
                "ACCOUNT_UTF8_INVALID",
                ACCOUNT_RELATIVE,
                "The account state is not valid UTF-8."
            ));
            return;
        }
        if (text.isEmpty()) {
            report.addIssue(Issue.error(
                "ACCOUNT_EMPTY",
                ACCOUNT_RELATIVE,
                "The account state file is empty."
            ));
            return;
        }

        int firstNewline = text.indexOf('\n');
        String firstLine = firstNewline < 0 ? text : text.substring(0, firstNewline);
        if (firstLine.endsWith("\r")) {
            firstLine = firstLine.substring(0, firstLine.length() - 1);
        }

        if ("TSW6".equals(firstLine)) {
            inspectTsw6Accounts(source.bytes, text, report);
        } else {
            inspectLegacyAccounts(text, report);
        }
    }

    private static void inspectTsw6Accounts(byte[] sourceBytes, String text, Report report) {
        if (!text.endsWith("\n") || text.indexOf('\r') >= 0) {
            report.addIssue(Issue.error(
                "ACCOUNT_TSW6_NEWLINE_INVALID",
                ACCOUNT_RELATIVE,
                "TSW6 must use LF-only line endings and end with LF."
            ));
            return;
        }

        int newlineCount = count(text, '\n');
        if (newlineCount > MAX_ACCOUNT_RECORDS + 2) {
            report.addIssue(Issue.error(
                "ACCOUNT_RECORD_LIMIT",
                ACCOUNT_RELATIVE,
                "TSW6 contains more account rows than the supported limit."
            ));
            return;
        }

        String body = text.substring(0, text.length() - 1);
        String[] lines = splitLimited(body, '\n', MAX_ACCOUNT_RECORDS + 2);
        if (lines.length < 2) {
            report.addIssue(Issue.error(
                "ACCOUNT_TSW6_TRAILER_INVALID",
                ACCOUNT_RELATIVE,
                "TSW6 is missing its integrity trailer."
            ));
            return;
        }

        String trailerLine = lines[lines.length - 1];
        String[] trailer = splitLimited(trailerLine, '\t', 5);
        if (trailer.length != 4 || !"END".equals(trailer[0])) {
            report.addIssue(Issue.error(
                "ACCOUNT_TSW6_TRAILER_INVALID",
                ACCOUNT_RELATIVE,
                "TSW6 has a malformed integrity trailer."
            ));
            return;
        }

        int rowCount = lines.length - 2;
        report.accountCount = rowCount;
        if (rowCount > MAX_ACCOUNT_RECORDS) {
            report.addIssue(Issue.error(
                "ACCOUNT_RECORD_LIMIT",
                ACCOUNT_RELATIVE,
                "TSW6 contains more account rows than the supported limit."
            ));
        }
        if (!Integer.toString(rowCount).equals(trailer[1])) {
            report.addIssue(Issue.error(
                "ACCOUNT_TSW6_COUNT_MISMATCH",
                ACCOUNT_RELATIVE,
                "TSW6 trailer count does not equal the number of account rows."
            ));
        }

        StringBuilder payloadBuilder = new StringBuilder();
        for (int i = 0; i < lines.length - 1; i++) {
            payloadBuilder.append(lines[i]).append('\n');
        }
        byte[] payload = payloadBuilder.toString().getBytes(StandardCharsets.UTF_8);
        if (!Long.toString(payload.length).equals(trailer[2])) {
            report.addIssue(Issue.error(
                "ACCOUNT_TSW6_LENGTH_MISMATCH",
                ACCOUNT_RELATIVE,
                "TSW6 trailer length does not equal the payload UTF-8 byte length."
            ));
        }

        String metadata = "END\t" + trailer[1] + "\t" + trailer[2];
        String expectedDigest = stateDigest(payload, metadata);
        if (!expectedDigest.equals(trailer[3])) {
            report.addIssue(Issue.error(
                "ACCOUNT_TSW6_SHA_MISMATCH",
                ACCOUNT_RELATIVE,
                "TSW6 payload and metadata SHA-256 does not match the trailer."
            ));
        }
        if (sourceBytes.length != payload.length + metadata.getBytes(StandardCharsets.UTF_8).length
            + trailer[3].getBytes(StandardCharsets.UTF_8).length + 2) {
            report.addIssue(Issue.error(
                "ACCOUNT_TSW6_SHAPE_INVALID",
                ACCOUNT_RELATIVE,
                "TSW6 byte layout does not match the expected trailer layout."
            ));
        }

        String[] rows = new String[Math.max(0, lines.length - 2)];
        System.arraycopy(lines, 1, rows, 0, rows.length);
        inspectAccountRows("TSW6", rows, report);
    }

    private static void inspectLegacyAccounts(String text, Report report) {
        String normalized = text.replace("\r\n", "\n");
        if (normalized.indexOf('\r') >= 0) {
            report.addIssue(Issue.error(
                "ACCOUNT_LEGACY_NEWLINE_INVALID",
                ACCOUNT_RELATIVE,
                "Legacy account state contains an invalid line ending."
            ));
            return;
        }

        List<String> lines = nonBlankLinesLimited(normalized, MAX_ACCOUNT_RECORDS + 2);
        if (lines.size() < 2) {
            report.addIssue(Issue.error(
                "ACCOUNT_LEGACY_EMPTY",
                ACCOUNT_RELATIVE,
                "A legacy TSW account file must contain at least one non-empty account row."
            ));
            return;
        }
        if (lines.size() > MAX_ACCOUNT_RECORDS + 1) {
            report.addIssue(Issue.error(
                "ACCOUNT_RECORD_LIMIT",
                ACCOUNT_RELATIVE,
                "The legacy account file contains more rows than the supported limit."
            ));
            return;
        }

        String header = lines.get(0);
        if (!Set.of("TSW1", "TSW2", "TSW3", "TSW4", "TSW5").contains(header)) {
            report.addIssue(Issue.error(
                "ACCOUNT_FORMAT_UNSUPPORTED",
                ACCOUNT_RELATIVE,
                "The account state header is not a supported TSW format."
            ));
            return;
        }
        report.accountFormat = header;
        String[] rows = lines.subList(1, lines.size()).toArray(String[]::new);
        report.accountCount = rows.length;
        inspectAccountRows(header, rows, report);
    }

    private static void inspectAccountRows(String header, String[] rows, Report report) {
        if ("TSW6".equals(header)) {
            report.accountFormat = header;
        }
        int expectedFields = switch (header) {
            case "TSW6", "TSW5" -> 23;
            case "TSW4" -> 22;
            case "TSW3" -> 21;
            case "TSW2" -> 19;
            case "TSW1" -> 15;
            default -> -1;
        };
        if (expectedFields < 0) {
            report.addIssue(Issue.error(
                "ACCOUNT_FORMAT_UNSUPPORTED",
                ACCOUNT_RELATIVE,
                "The account state header is not a supported TSW format."
            ));
            return;
        }

        Map<String, Integer> uuidFirstRecord = new HashMap<>();
        Map<String, Integer> usernameFirstRecord = new HashMap<>();
        for (int index = 0; index < rows.length; index++) {
            int record = index + 1;
            String row = rows[index];
            if (row.isBlank()) {
                report.addIssue(Issue.error(
                    "ACCOUNT_EMPTY_RECORD",
                    ACCOUNT_RELATIVE,
                    record,
                    null,
                    "The account file contains an empty account row."
                ));
                continue;
            }
            String[] fields = splitLimited(row, '\t', expectedFields + 1);
            if (fields.length != expectedFields) {
                report.addIssue(Issue.error(
                    "ACCOUNT_COLUMN_COUNT",
                    ACCOUNT_RELATIVE,
                    record,
                    null,
                    "The account row column count does not match its TSW version."
                ));
                continue;
            }

            DecodedAccount account;
            try {
                account = decodeAccount(header, fields, report, record);
            } catch (AccountFieldException error) {
                report.addIssue(Issue.error(
                    error.code,
                    ACCOUNT_RELATIVE,
                    record,
                    null,
                    error.getMessage()
                ));
                continue;
            } catch (IllegalArgumentException | ArithmeticException error) {
                report.addIssue(Issue.error(
                    "ACCOUNT_FIELD_INVALID",
                    ACCOUNT_RELATIVE,
                    record,
                    null,
                    "The account row contains an invalid encoded or numeric field."
                ));
                continue;
            }

            Integer firstUuid = uuidFirstRecord.putIfAbsent(account.uuid, record);
            if (firstUuid != null) {
                report.addIssue(Issue.error(
                    "ACCOUNT_DUPLICATE_UUID",
                    ACCOUNT_RELATIVE,
                    record,
                    firstUuid,
                    "Duplicate account UUID key."
                ));
            }
            Integer firstUsername = usernameFirstRecord.putIfAbsent(account.username, record);
            if (firstUsername != null) {
                report.addIssue(Issue.error(
                    "ACCOUNT_DUPLICATE_USERNAME",
                    ACCOUNT_RELATIVE,
                    record,
                    firstUsername,
                    "Duplicate account username key."
                ));
            }
            account.ledgerIssue.ifPresent(issue ->
                report.addIssue(Issue.error(
                    issue,
                    ACCOUNT_RELATIVE,
                    record,
                    null,
                    "The account ledger is invalid or contains a duplicate key summary."
                ))
            );
        }
    }

    private static DecodedAccount decodeAccount(
        String header,
        String[] fields,
        Report report,
        int record
    ) {
        String uuid;
        String username;
        long coins;
        long pending;
        int rankIndex;
        int winsInRank;
        int matchSpend;
        int lastChargeAmount;
        String lastChargeMatch;
        String lastChargeState;
        String ledger = null;

        switch (header) {
            case "TSW1" -> {
                username = decodeText(fields[0]);
                uuid = "legacy:" + username;
                coins = parseLong(fields[1]);
                matchSpend = parseInt(fields[2]);
                lastChargeMatch = decodeOptionalText(fields[3]);
                decodeOptionalText(fields[4]);
                decodeBytes(fields[5]);
                decodeBytes(fields[6]);
                decodeBytes(fields[7]);
                parseOptionalLong(fields[8]);
                decodeOptionalText(fields[9]);
                decodeOptionalText(fields[10]);
                decodeOptionalText(fields[11]);
                parseInt(fields[12]);
                lastChargeAmount = parseInt(fields[13]);
                lastChargeState = decodeOptionalText(fields[14]);
                pending = 0;
                rankIndex = 1;
                winsInRank = 0;
            }
            case "TSW2" -> {
                uuid = decodeText(fields[0]);
                username = decodeText(fields[1]);
                decodeText(fields[2]);
                rankIndex = parseInt(fields[3]);
                coins = parseLong(fields[4]);
                pending = parseLong(fields[5]);
                matchSpend = parseInt(fields[6]);
                decodeBytes(fields[7]);
                decodeBytes(fields[8]);
                decodeBytes(fields[9]);
                parseOptionalLong(fields[10]);
                decodeOptionalText(fields[11]);
                decodeOptionalText(fields[12]);
                decodeOptionalText(fields[13]);
                parseInt(fields[14]);
                lastChargeMatch = decodeOptionalText(fields[15]);
                lastChargeAmount = parseInt(fields[16]);
                lastChargeState = decodeOptionalText(fields[17]);
                decodeOptionalText(fields[18]);
                winsInRank = 0;
            }
            default -> {
                uuid = decodeText(fields[0]);
                username = decodeText(fields[1]);
                decodeText(fields[2]);
                rankIndex = parseInt(fields[3]);
                coins = parseLong(fields[4]);
                pending = parseLong(fields[5]);
                winsInRank = parseInt(fields[6]);
                matchSpend = parseInt(fields[7]);
                decodeBytes(fields[8]);
                decodeBytes(fields[9]);
                decodeBytes(fields[10]);
                parseOptionalLong(fields[11]);
                decodeOptionalText(fields[12]);
                decodeOptionalText(fields[13]);
                decodeOptionalText(fields[14]);
                parseInt(fields[15]);
                lastChargeMatch = decodeOptionalText(fields[16]);
                lastChargeAmount = parseInt(fields[17]);
                lastChargeState = decodeOptionalText(fields[18]);
                decodeOptionalText(fields[19]);
                decodeOptionalText(fields[20]);
                if (fields.length >= 22) {
                    parseOptionalLong(fields[21]);
                }
                if (fields.length >= 23) {
                    ledger = fields[22];
                }
            }
        }

        validateAccountKey(uuid, username);
        if (coins < 0 || coins > MAX_COINS) {
            throw new IllegalArgumentException("invalid coins");
        }
        if (pending < 0) {
            throw new IllegalArgumentException("invalid pending");
        }
        if (rankIndex < 0 || rankIndex > MAX_RANK_INDEX) {
            throw new IllegalArgumentException("invalid rank");
        }
        if (winsInRank < 0 || winsInRank > MAX_WINS_IN_RANK) {
            throw new IllegalArgumentException("invalid wins");
        }
        if (matchSpend < 0 || matchSpend > HARD_MAX_SPEND
            || lastChargeAmount < 0 || lastChargeAmount > HARD_MAX_SPEND) {
            throw new IllegalArgumentException("invalid spend");
        }
        if ((ledger == null || ledger.isEmpty()) && lastChargeMatch != null) {
            String effectiveChargeState =
                lastChargeState == null ? "INSUFFICIENT" : lastChargeState;
            if (!Set.of("CHARGED", "REFUNDED", "INSUFFICIENT").contains(effectiveChargeState)) {
                throw new AccountFieldException(
                    "ACCOUNT_LEGACY_CHARGE_STATE_INVALID",
                    "The legacy empty ledger has an invalid charge state."
                );
            }
        }

        String ledgerIssue = ledger == null ? null : validateLedger(ledger);
        return new DecodedAccount(uuid, username, java.util.Optional.ofNullable(ledgerIssue));
    }

    private static void validateAccountKey(String uuid, String username) {
        if (uuid.isEmpty() || uuid.length() > 128 || !uuid.strip().equals(uuid)
            || uuid.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid uuid");
        }
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            throw new IllegalArgumentException("invalid username");
        }
    }

    private static String validateLedger(String serialized) {
        if (serialized.isEmpty()) {
            return null;
        }
        int maxLength = LEDGER_MAX_ENTRIES * (LEDGER_RECORD_LENGTH + 1) - 1;
        if (serialized.length() > maxLength) {
            return "ACCOUNT_LEDGER_INVALID";
        }
        String[] rows = splitLimited(serialized, ',', LEDGER_MAX_ENTRIES + 1);
        if (rows.length > LEDGER_MAX_ENTRIES) {
            return "ACCOUNT_LEDGER_INVALID";
        }
        Set<String> keys = new HashSet<>();
        for (String row : rows) {
            if (row.length() != LEDGER_RECORD_LENGTH) {
                return "ACCOUNT_LEDGER_INVALID";
            }
            String keyHash = row.substring(0, 16);
            for (int i = 0; i < keyHash.length(); i++) {
                if (!isBase64Url(keyHash.charAt(i))) {
                    return "ACCOUNT_LEDGER_INVALID";
                }
            }
            char state = row.charAt(16);
            if ("CRI-".indexOf(state) < 0) {
                return "ACCOUNT_LEDGER_INVALID";
            }
            int amount;
            try {
                amount = Integer.parseInt(row.substring(17, 19), 36);
            } catch (NumberFormatException error) {
                return "ACCOUNT_LEDGER_INVALID";
            }
            if (amount < 0 || amount > HARD_MAX_SPEND) {
                return "ACCOUNT_LEDGER_INVALID";
            }
            char award = row.charAt(19);
            char win = row.charAt(20);
            if ((award != '0' && award != '1') || (win != '0' && win != '1')) {
                return "ACCOUNT_LEDGER_INVALID";
            }
            if (state == '-' && award == '0' && win == '0') {
                return "ACCOUNT_LEDGER_INVALID";
            }
            if (!keys.add(keyHash)) {
                return "ACCOUNT_LEDGER_DUPLICATE_KEY";
            }
        }
        return null;
    }

    private static void inspectJournals(SafeRoot root, Report report) {
        Path journalDirectory = resolveRequiredDirectory(root, JOURNAL_RELATIVE, report);
        if (journalDirectory == null) {
            report.addIssue(Issue.error(
                "JOURNAL_DIRECTORY_MISSING",
                JOURNAL_RELATIVE,
                "The required settlement journal directory is missing."
            ));
            return;
        }
        String archiveRelative = JOURNAL_RELATIVE + "/archive";
        Path archiveDirectory = resolveRequiredDirectory(root, archiveRelative, report);
        if (archiveDirectory == null) {
            report.addIssue(Issue.error(
                "JOURNAL_ARCHIVE_MISSING",
                archiveRelative,
                "The required settlement journal archive directory is missing."
            ));
        }

        JournalTracker tracker = new JournalTracker();
        inspectActiveJournalDirectory(root, journalDirectory, tracker, report);
        if (archiveDirectory != null) {
            inspectArchiveDirectory(root, archiveDirectory, tracker, report);
        }
    }

    private static void inspectActiveJournalDirectory(
        SafeRoot root,
        Path directory,
        JournalTracker tracker,
        Report report
    ) {
        List<Path> entries = listDirectory(directory, JOURNAL_RELATIVE, report);
        for (Path entry : entries) {
            BasicFileAttributes attributes = readAttributesNoFollow(entry, report);
            if (attributes == null) {
                continue;
            }
            if (attributes.isSymbolicLink() || attributes.isOther()) {
                report.manifestIncomplete = true;
                report.addIssue(Issue.error(
                    "SOURCE_SYMLINK",
                    relativePath(root, entry, report),
                    "Symbolic links and reparse points are not accepted in journal sources."
                ));
                continue;
            }
            if (!attributes.isRegularFile() || !entry.getFileName().toString().endsWith(".properties")) {
                continue;
            }
            processJournalFile(root, entry, JournalLocation.ACTIVE, tracker, report);
        }
    }

    private static void inspectArchiveDirectory(
        SafeRoot root,
        Path directory,
        JournalTracker tracker,
        Report report
    ) {
        try {
            Files.walkFileTree(
                directory,
                EnumSet.noneOf(FileVisitOption.class),
                Integer.MAX_VALUE,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(
                        Path dir,
                        BasicFileAttributes attributes
                    ) {
                        if (attributes.isSymbolicLink() || attributes.isOther()) {
                            report.manifestIncomplete = true;
                            report.addIssue(Issue.error(
                                "SOURCE_SYMLINK",
                                relativePath(root, dir, report),
                                "Symbolic links and reparse points are not accepted in journal sources."
                            ));
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(
                        Path file,
                        BasicFileAttributes attributes
                    ) {
                        if (attributes.isSymbolicLink() || attributes.isOther()) {
                            report.manifestIncomplete = true;
                            report.addIssue(Issue.error(
                                "SOURCE_SYMLINK",
                                relativePath(root, file, report),
                                "Symbolic links and reparse points are not accepted in journal sources."
                            ));
                            return FileVisitResult.CONTINUE;
                        }
                        if (attributes.isRegularFile()
                            && file.getFileName().toString().endsWith(".properties")) {
                            processJournalFile(root, file, JournalLocation.ARCHIVE, tracker, report);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException error) {
                        report.addIssue(Issue.error(
                            "SOURCE_UNREADABLE",
                            relativePath(root, file, report),
                            "A journal source could not be inspected."
                        ));
                        return FileVisitResult.CONTINUE;
                    }
                }
            );
        } catch (IOException | SecurityException error) {
            report.addIssue(Issue.error(
                "JOURNAL_ARCHIVE_UNREADABLE",
                JOURNAL_RELATIVE + "/archive",
                "The journal archive could not be walked safely."
            ));
        }
    }

    private static void processJournalFile(
        SafeRoot root,
        Path file,
        JournalLocation location,
        JournalTracker tracker,
        Report report
    ) {
        String relative = relativePath(root, file, report);
        SourceFile source = readSourceFile(root, file, relative, MAX_JOURNAL_BYTES, report);
        if (source == null || source.bytes == null) {
            report.manifestIncomplete = true;
            return;
        }
        if (location == JournalLocation.ACTIVE) {
            report.activeJournalFiles++;
        } else {
            report.archiveJournalFiles++;
        }

        TrackingProperties properties = new TrackingProperties();
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try (Reader reader = new InputStreamReader(
            new ByteArrayInputStream(source.bytes),
            decoder
        )) {
            properties.load(reader);
        } catch (CharacterCodingException error) {
            report.addIssue(Issue.error(
                "JOURNAL_UTF8_INVALID",
                relative,
                "The journal file is not valid UTF-8."
            ));
            return;
        } catch (IllegalArgumentException | IOException error) {
            report.addIssue(Issue.error(
                "JOURNAL_PROPERTIES_INVALID",
                relative,
                "The journal file is not compatible with java.util.Properties."
            ));
            return;
        }

        if (properties.duplicate) {
            report.addIssue(Issue.error(
                "JOURNAL_DUPLICATE_PROPERTY",
                relative,
                "The journal file contains a duplicate property key."
            ));
        }

        JournalRecord record;
        try {
            record = validateJournalRecord(properties, file, relative, location);
        } catch (JournalValidationException error) {
            report.addIssue(Issue.error(error.code, relative, error.getMessage()));
            return;
        } catch (IllegalArgumentException | ArithmeticException error) {
            report.addIssue(Issue.error(
                "JOURNAL_PROPERTY_INVALID",
                relative,
                "A known journal property has an invalid value."
            ));
            return;
        }

        String firstPath = tracker.byKey.putIfAbsent(record.key, relative);
        if (firstPath != null) {
            report.addIssue(Issue.duplicate(
                "JOURNAL_DUPLICATE_KEY",
                relative,
                firstPath,
                "Duplicate settlement journal record key."
            ));
        }
    }

    private static JournalRecord validateJournalRecord(
        Properties properties,
        Path file,
        String relative,
        JournalLocation location
    ) {
        String version = required(properties, "version");
        String key = required(properties, "key");
        String state = required(properties, "state");
        String reason = required(properties, "reason");
        String countText = required(properties, "count");

        if (!"1".equals(version)) {
            throw invalid("JOURNAL_VERSION_UNSUPPORTED", "The journal version is not 1.");
        }
        if (key.isBlank() || key.length() > MAX_JOURNAL_KEY_LENGTH) {
            throw invalid("JOURNAL_KEY_INVALID", "The journal key is empty or too long.");
        }
        if (!JOURNAL_STATES.contains(state)) {
            throw invalid("JOURNAL_STATE_INVALID", "The journal state is not recognized.");
        }
        if (reason.length() > MAX_JOURNAL_REASON_LENGTH) {
            throw invalid("JOURNAL_REASON_INVALID", "The journal reason is too long.");
        }

        int count = Integer.parseInt(countText);
        if (count < 0 || count > MAX_JOURNAL_MEMBERS) {
            throw invalid("JOURNAL_COUNT_INVALID", "The journal member count is out of range.");
        }

        Set<String> memberUsernames = new HashSet<>();
        for (int i = 0; i < count; i++) {
            String username = required(properties, i + ".username");
            String participant = required(properties, i + ".participant");
            String slotText = required(properties, i + ".slot");
            String name = required(properties, i + ".name");
            String rewardText = required(properties, i + ".reward");
            String wonText = required(properties, i + ".won");

            if (username.isBlank() || username.length() > MAX_MEMBER_USERNAME_LENGTH) {
                throw invalid(
                    "JOURNAL_MEMBER_INVALID",
                    "A journal member username is empty or too long."
                );
            }
            if (participant.length() > MAX_MEMBER_TEXT_LENGTH
                || name.length() > MAX_MEMBER_TEXT_LENGTH) {
                throw invalid(
                    "JOURNAL_MEMBER_INVALID",
                    "A journal member field exceeds the supported length."
                );
            }
            int slot = Integer.parseInt(slotText);
            long reward = Long.parseLong(rewardText);
            if (slot < 0 || reward < 0) {
                throw invalid(
                    "JOURNAL_MEMBER_INVALID",
                    "A journal member slot or reward is negative."
                );
            }
            if (!"true".equals(wonText) && !"false".equals(wonText)) {
                throw invalid(
                    "JOURNAL_MEMBER_INVALID",
                    "A journal member won flag is not a strict boolean."
                );
            }
            if (!memberUsernames.add(username)) {
                throw invalid(
                    "JOURNAL_DUPLICATE_MEMBER",
                    "A journal record contains duplicate member usernames."
                );
            }
        }

        String hash = sha256Hex(key.getBytes(StandardCharsets.UTF_8));
        String expected = location == JournalLocation.ACTIVE
            ? JOURNAL_RELATIVE + "/" + hash + ".properties"
            : JOURNAL_RELATIVE + "/archive/" + hash.substring(0, 2)
                + "/" + hash + ".properties";
        if (!expected.equals(relative)) {
            throw invalid(
                "JOURNAL_FILENAME_MISMATCH",
                "The journal filename does not match the SHA-256 of its key and location."
            );
        }
        return new JournalRecord(key);
    }

    private static String required(Properties properties, String name) {
        String value = properties.getProperty(name);
        if (value == null) {
            throw invalid(
                "JOURNAL_PROPERTY_MISSING",
                "A required journal property is missing."
            );
        }
        return value;
    }

    private static JournalValidationException invalid(String code, String message) {
        return new JournalValidationException(code, message);
    }

    private static Path resolveRequiredFile(SafeRoot root, String relative, Report report) {
        List<String> parts = safeRelativeParts(relative, report);
        if (parts.isEmpty()) {
            return null;
        }
        Path current = root.absolute;
        for (int i = 0; i < parts.size(); i++) {
            current = current.resolve(parts.get(i));
            BasicFileAttributes attributes = readAttributesNoFollow(current, report);
            if (attributes == null) {
                return null;
            }
            if (!verifyPathSafety(root, current, attributes, report)) {
                return null;
            }
            boolean last = i == parts.size() - 1;
            if (!last && !attributes.isDirectory()) {
                report.addIssue(Issue.error(
                    "SOURCE_PARENT_NOT_DIRECTORY",
                    relative,
                    "A parent component of a required source is not a directory."
                ));
                return null;
            }
            if (last && !attributes.isRegularFile()) {
                report.addIssue(Issue.error(
                    "SOURCE_NOT_REGULAR",
                    relative,
                    "The required source is not a regular file."
                ));
                return null;
            }
        }
        return current;
    }

    private static Path resolveRequiredDirectory(SafeRoot root, String relative, Report report) {
        List<String> parts = safeRelativeParts(relative, report);
        if (parts.isEmpty()) {
            return null;
        }
        Path current = root.absolute;
        for (String part : parts) {
            current = current.resolve(part);
            BasicFileAttributes attributes = readAttributesNoFollow(current, report);
            if (attributes == null) {
                return null;
            }
            if (!verifyPathSafety(root, current, attributes, report)) {
                return null;
            }
            if (!attributes.isDirectory()) {
                report.addIssue(Issue.error(
                    "SOURCE_NOT_DIRECTORY",
                    relative,
                    "A required journal source is not a directory."
                ));
                return null;
            }
        }
        return current;
    }

    private static List<String> safeRelativeParts(String relative, Report report) {
        Path path = Paths.get(relative);
        if (path.isAbsolute() || path.normalize().startsWith("..")) {
            report.addIssue(Issue.error(
                "SOURCE_PATH_OUTSIDE_ROOT",
                "<internal>",
                "An internal source path escaped the supplied root."
            ));
            return Collections.emptyList();
        }
        List<String> parts = new ArrayList<>();
        for (Path part : path) {
            String value = part.toString();
            if (value.isEmpty() || ".".equals(value) || "..".equals(value)) {
                report.addIssue(Issue.error(
                    "SOURCE_PATH_OUTSIDE_ROOT",
                    "<internal>",
                    "An internal source path escaped the supplied root."
                ));
                return Collections.emptyList();
            }
            parts.add(value);
        }
        return parts;
    }

    private static boolean verifyPathSafety(
        SafeRoot root,
        Path path,
        BasicFileAttributes attributes,
        Report report
    ) {
        String relative = relativePath(root, path, report);
        if (attributes.isSymbolicLink() || attributes.isOther()) {
            report.addIssue(Issue.error(
                "SOURCE_SYMLINK",
                relative,
                "Symbolic links and reparse points are not accepted in source paths."
            ));
            return false;
        }
        try {
            Path real = path.toRealPath();
            if (!real.startsWith(root.real)) {
                report.addIssue(Issue.error(
                    "SOURCE_PATH_OUTSIDE_ROOT",
                    relative,
                    "A source path resolves outside the supplied root."
                ));
                return false;
            }
        } catch (IOException | SecurityException error) {
            report.addIssue(Issue.error(
                "SOURCE_UNREADABLE",
                relative,
                "A source path could not be resolved safely."
            ));
            return false;
        }
        return true;
    }

    private static SourceFile readSourceFile(
        SafeRoot root,
        Path file,
        String relative,
        long maxBytes,
        Report report
    ) {
        BasicFileAttributes before = readAttributesNoFollow(file, report);
        if (before == null || !verifyPathSafety(root, file, before, report)) {
            report.manifestIncomplete = true;
            return null;
        }
        if (!before.isRegularFile()) {
            report.addIssue(Issue.error(
                "SOURCE_NOT_REGULAR",
                relative,
                "A source file is not a regular file."
            ));
            report.manifestIncomplete = true;
            return null;
        }
        if (before.size() > maxBytes) {
            report.manifestIncomplete = true;
            report.addIssue(Issue.error(
                "SOURCE_TOO_LARGE",
                relative,
                "A source file exceeds the size accepted by the existing implementation."
            ));
            return new SourceFile(before.size(), null, null);
        }

        MessageDigest digest = sha256();
        ByteArrayOutputStream kept = new ByteArrayOutputStream(
            (int) Math.min(before.size(), 64L * 1024L)
        );
        long total = 0;
        boolean tooLarge = false;
        try (FileChannel channel = FileChannel.open(
            file,
            StandardOpenOption.READ,
            LinkOption.NOFOLLOW_LINKS
        );
             InputStream input = Channels.newInputStream(channel)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                if (total + read > maxBytes) {
                    tooLarge = true;
                    break;
                }
                digest.update(buffer, 0, read);
                total += read;
                kept.write(buffer, 0, read);
            }
        } catch (IOException | SecurityException error) {
            report.addIssue(Issue.error(
                "SOURCE_UNREADABLE",
                relative,
                "A source file could not be read safely."
            ));
            report.manifestIncomplete = true;
            return null;
        }

        if (tooLarge) {
            report.manifestIncomplete = true;
            report.addIssue(Issue.error(
                "SOURCE_TOO_LARGE",
                relative,
                "A source file exceeds the size accepted by the existing implementation."
            ));
            return new SourceFile(total, null, null);
        }

        String hash = hex(digest.digest());
        report.manifest.add(new ManifestEntry(relative, total, hash));
        BasicFileAttributes after = readAttributesNoFollow(file, report);
        if (after == null
            || after.isSymbolicLink()
            || after.isOther()
            || after.size() != before.size()
            || !Objects.equals(after.lastModifiedTime(), before.lastModifiedTime())
            || !Objects.equals(after.fileKey(), before.fileKey())
            || total != before.size()) {
            report.addIssue(Issue.error(
                "SOURCE_CHANGED",
                relative,
                "A source file changed while it was being inspected."
            ));
            report.manifestIncomplete = true;
        }
        return new SourceFile(total, hash, kept.toByteArray());
    }

    private static List<Path> listDirectory(Path directory, String relative, Report report) {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                entries.add(entry);
            }
        } catch (IOException | SecurityException error) {
            report.addIssue(Issue.error(
                "SOURCE_UNREADABLE",
                relative,
                "A source directory could not be listed safely."
            ));
        }
        entries.sort(Comparator.comparing(path -> path.getFileName().toString()));
        return entries;
    }

    private static BasicFileAttributes readAttributesNoFollow(Path path, Report report) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException error) {
            String relative = path.toString().replace('\\', '/');
            report.addIssue(Issue.error(
                "SOURCE_MISSING",
                relative,
                "A required source path is missing."
            ));
        } catch (IOException | SecurityException error) {
            String relative = path.toString().replace('\\', '/');
            report.addIssue(Issue.error(
                "SOURCE_UNREADABLE",
                relative,
                "A required source path could not be inspected safely."
            ));
        }
        return null;
    }

    private static String relativePath(SafeRoot root, Path path, Report report) {
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.startsWith(root.absolute)) {
            report.addIssue(Issue.error(
                "SOURCE_PATH_OUTSIDE_ROOT",
                "<outside-root>",
                "A source path escaped the supplied root."
            ));
            return "<outside-root>";
        }
        String relative = root.absolute.relativize(absolute).toString().replace('\\', '/');
        if (!isValidUtf8(relative)) {
            report.addIssue(Issue.error(
                "SOURCE_PATH_ENCODING_INVALID",
                "<invalid-utf8-path>",
                "A source path cannot be represented as valid UTF-8."
            ));
            return "<invalid-utf8-path>";
        }
        return relative;
    }

    private static boolean isValidUtf8(String value) {
        try {
            StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value));
            return true;
        } catch (CharacterCodingException error) {
            return false;
        }
    }

    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException error) {
            return null;
        }
    }

    private static String decodeText(String encoded) {
        String decoded = decodeUtf8(URL_DECODER.decode(encoded));
        if (decoded == null) {
            throw new AccountFieldException(
                "ACCOUNT_FIELD_UTF8_INVALID",
                "An encoded account text field is not valid UTF-8."
            );
        }
        return decoded;
    }

    private static String decodeOptionalText(String encoded) {
        return encoded.isEmpty() ? null : decodeText(encoded);
    }

    private static byte[] decodeBytes(String encoded) {
        return encoded.isEmpty() ? null : URL_DECODER.decode(encoded);
    }

    private static long parseLong(String value) {
        return Long.parseLong(value);
    }

    private static long parseOptionalLong(String value) {
        return value.isEmpty() ? 0 : Long.parseLong(value);
    }

    private static int parseInt(String value) {
        return Integer.parseInt(value);
    }

    private static int count(String value, char target) {
        int total = 0;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == target) {
                total++;
            }
        }
        return total;
    }

    private static String[] splitLimited(String value, char delimiter, int limit) {
        return value.split(Pattern.quote(String.valueOf(delimiter)), limit);
    }

    private static List<String> nonBlankLinesLimited(String value, int limit) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (start <= value.length() && lines.size() < limit) {
            int newline = value.indexOf('\n', start);
            int end = newline < 0 ? value.length() : newline;
            String line = value.substring(start, end);
            if (!line.isBlank()) {
                lines.add(line);
            }
            if (newline < 0) {
                break;
            }
            start = newline + 1;
        }
        if (lines.size() == limit) {
            int lastPassed = start;
            while (lastPassed < value.length()) {
                int newline = value.indexOf('\n', lastPassed);
                int end = newline < 0 ? value.length() : newline;
                if (!value.substring(lastPassed, end).isBlank()) {
                    lines.add("<too-many-lines>");
                    break;
                }
                if (newline < 0) {
                    break;
                }
                lastPassed = newline + 1;
            }
        }
        return lines;
    }

    private static boolean isBase64Url(char value) {
        return value >= 'A' && value <= 'Z'
            || value >= 'a' && value <= 'z'
            || value >= '0' && value <= '9'
            || value == '-' || value == '_';
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        return hex(sha256().digest(bytes));
    }

    private static String stateDigest(byte[] payload, String metadata) {
        MessageDigest digest = sha256();
        digest.update(payload);
        digest.update(metadata.getBytes(StandardCharsets.UTF_8));
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        char[] output = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            output[i * 2] = HEX[value >>> 4];
            output[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(output);
    }

    private static String usageJson() {
        return "{\"status\":\"USAGE\",\"message\":\"Usage: java "
            + "SearchWithdrawMigrationPreflight.java <old-service-root>\"}";
    }

    private record SafeRoot(Path absolute, Path real) {}

    private record SourceFile(long bytesRead, String sha256, byte[] bytes) {}

    record ManifestEntry(String path, long bytes, String sha256) {}

    private record DecodedAccount(
        String uuid,
        String username,
        java.util.Optional<String> ledgerIssue
    ) {}

    private record JournalRecord(String key) {}

    private enum JournalLocation {
        ACTIVE,
        ARCHIVE
    }

    private static final class JournalTracker {
        private final Map<String, String> byKey = new LinkedHashMap<>();
    }

    private static final class AccountFieldException extends IllegalArgumentException {
        private final String code;

        private AccountFieldException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static final class TrackingProperties extends Properties {
        private boolean duplicate;

        @Override
        public synchronized Object put(Object key, Object value) {
            if (containsKey(key)) {
                duplicate = true;
            }
            return super.put(key, value);
        }
    }

    private static final class JournalValidationException extends IllegalArgumentException {
        private final String code;

        private JournalValidationException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    static final class Issue {
        final String severity;
        final String code;
        final String path;
        final Integer record;
        final Integer firstRecord;
        final String firstPath;
        final String message;

        private Issue(
            String severity,
            String code,
            String path,
            Integer record,
            Integer firstRecord,
            String firstPath,
            String message
        ) {
            this.severity = severity;
            this.code = code;
            this.path = path;
            this.record = record;
            this.firstRecord = firstRecord;
            this.firstPath = firstPath;
            this.message = message;
        }

        static Issue error(String code, String path, String message) {
            return new Issue("ERROR", code, path, null, null, null, message);
        }

        static Issue error(
            String code,
            String path,
            Integer record,
            Integer firstRecord,
            String message
        ) {
            return new Issue("ERROR", code, path, record, firstRecord, null, message);
        }

        static Issue duplicate(
            String code,
            String path,
            String firstPath,
            String message
        ) {
            return new Issue("ERROR", code, path, null, null, firstPath, message);
        }
    }

    static final class Report {
        boolean accountPresent;
        String accountFormat = "ABSENT";
        int accountCount;
        int activeJournalFiles;
        int archiveJournalFiles;
        final List<Issue> issues = new ArrayList<>();
        final List<ManifestEntry> manifest = new ArrayList<>();
        final List<String> limitations = new ArrayList<>();
        boolean manifestIncomplete;

        void addIssue(Issue issue) {
            issues.add(issue);
        }

        int errorCount() {
            int count = 0;
            for (Issue issue : issues) {
                if ("ERROR".equals(issue.severity)) {
                    count++;
                }
            }
            return count;
        }

        void finish() {
            manifest.sort(Comparator.comparing(ManifestEntry::path));
            issues.sort(Comparator
                .comparing((Issue issue) -> issue.path)
                .thenComparing(issue -> issue.code)
                .thenComparing(issue -> issue.record == null ? 0 : issue.record));
        }

        String toJson() {
            StringBuilder json = new StringBuilder();
            json.append("{\n");
            json.append("  \"formatVersion\": 1,\n");
            json.append("  \"tool\": \"search-withdraw-migration-preflight\",\n");
            json.append("  \"mode\": \"read-only\",\n");
            json.append("  \"status\": \"")
                .append(errorCount() == 0
                    ? "STRUCTURE_CHECK_PASSED"
                    : "STRUCTURE_CHECK_FAILED")
                .append("\",\n");
            json.append("  \"migrationGate\": \"NOT_EVALUATED\",\n");
            json.append("  \"reconciliation\": \"NOT_COMPLETED\",\n");
            json.append("  \"summary\": {\n");
            json.append("    \"accountFilePresent\": ").append(accountPresent).append(",\n");
            json.append("    \"accountFormat\": ").append(quote(accountFormat)).append(",\n");
            json.append("    \"accountCount\": ").append(accountCount).append(",\n");
            json.append("    \"journalActiveFiles\": ").append(activeJournalFiles).append(",\n");
            json.append("    \"journalArchiveFiles\": ").append(archiveJournalFiles).append(",\n");
            json.append("    \"manifestEntries\": ").append(manifest.size()).append(",\n");
            json.append("    \"manifestComplete\": ").append(!manifestIncomplete).append(",\n");
            json.append("    \"structureCheckPassed\": ")
                .append(errorCount() == 0).append(",\n");
            json.append("    \"reconciliationCompleted\": false,\n");
            json.append("    \"errors\": ").append(errorCount()).append(",\n");
            json.append("    \"warnings\": 0\n");
            json.append("  },\n");
            json.append("  \"issues\": [");
            for (int i = 0; i < issues.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                json.append("\n    ").append(issueJson(issues.get(i)));
            }
            if (!issues.isEmpty()) {
                json.append('\n');
            }
            json.append("  ],\n");
            json.append("  \"sourceManifest\": [");
            for (int i = 0; i < manifest.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                ManifestEntry entry = manifest.get(i);
                json.append("\n    {\"path\": ").append(quote(entry.path))
                    .append(", \"bytes\": ").append(entry.bytes)
                    .append(", \"sha256\": ").append(quote(entry.sha256))
                    .append('}');
            }
            if (!manifest.isEmpty()) {
                json.append('\n');
            }
            json.append("  ],\n");
            json.append("  \"limitations\": [");
            for (int i = 0; i < limitations.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                json.append("\n    ").append(quote(limitations.get(i)));
            }
            if (!limitations.isEmpty()) {
                json.append('\n');
            }
            json.append("  ]\n");
            json.append('}');
            return json.toString();
        }

        private static String issueJson(Issue issue) {
            StringBuilder json = new StringBuilder();
            json.append("{\"severity\": ").append(quote(issue.severity))
                .append(", \"code\": ").append(quote(issue.code))
                .append(", \"path\": ").append(quote(issue.path));
            if (issue.record != null) {
                json.append(", \"record\": ").append(issue.record);
            }
            if (issue.firstRecord != null) {
                json.append(", \"firstRecord\": ").append(issue.firstRecord);
            }
            if (issue.firstPath != null) {
                json.append(", \"firstPath\": ").append(quote(issue.firstPath));
            }
            json.append(", \"message\": ").append(quote(issue.message)).append('}');
            return json.toString();
        }
    }

    private static String quote(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 2);
        escaped.append('"');
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) {
                        escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        escaped.append('"');
        return escaped.toString();
    }

    private SearchWithdrawMigrationPreflight() {}
}
