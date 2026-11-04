package example.probe;

import tserver.api.*;
import tserver.api.gameplay.*;
import tserver.api.room.*;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Consumer;

/** JDK21 + published SDK only. Accepted is never evidence of execution or client ACK. */
public final class BasicRoomFeaturesProbe implements Plugin {
    private PluginContext context;
    private PluginRoomAutomation automation;
    private PluginLobbyAutomation lobby;
    private Registration subscription;
    private Path data;
    private Properties config;
    private long deadline;
    private int step, capacity;
    private boolean failed, passed, startSent, gateWritten, spectatorEnabled;
    private LobbyOperationId pending;
    private String pendingKey;
    private int pendingChangeCount;
    private Consumer<LobbyState> verifyPending;
    private MemberKey first, second, removed;
    private LobbyMapSelection skirmish, custom;
    private final List<Map<String, Object>> operations = new ArrayList<>();
    private final List<Map<String, Object>> mapReadbacks = new ArrayList<>();
    private final List<Long> gameTicks = new ArrayList<>();
    private final Map<String, Integer> aliveUnitsBySlot = new LinkedHashMap<>();
    private Map<Integer, Integer> playingSlots = new LinkedHashMap<>();
    private GameplayContext gameplayContext;
    private Object matchRef;
    private long nextUnitRead, lastTick = -1;
    private boolean startReceiptSeen;

    /** Position is refreshed from each snapshot; it is deliberately not part of stable identity. */
    private record MemberKey(String id, long joinSequence) {
        static MemberKey of(LobbyMemberState member) {
            return new MemberKey(member.getId(), member.getJoinSequence());
        }
        boolean matches(LobbyMemberState member) {
            return id.equals(member.getId()) && joinSequence == member.getJoinSequence();
        }
    }

    @Override public void onEnable(PluginContext value) {
        context = value;
        data = value.getDataDirectory();
        try {
            Files.createDirectories(data);
            config = properties(data.resolve("probe.properties"));
            require(Runtime.version().feature() == 21, "JDK21 required");
            require(PluginApiLevel.CURRENT == Integer.parseInt(required("api.level")),
                    "SDK API level differs from the verified release");
            capacity = Integer.parseInt(required("capacity"));
            int seconds = Integer.parseInt(required("timeout.seconds"));
            require(seconds >= 1 && seconds <= 180, "Invalid bounded timeout");
            deadline = System.nanoTime() + seconds * 1_000_000_000L;
            spectatorEnabled = Boolean.parseBoolean(required("ai.spectator"));
            skirmish = new LobbyMapSelection(LobbyMapType.SKIRMISH, required("skirmish.id"));
            custom = new LobbyMapSelection(LobbyMapType.CUSTOM, required("custom.id"));
            require(custom.getId().contains("/") && custom.getId().contains(" "), "Full nested CUSTOM fixture ID required");
            require(hash(Path.of(required("fixture.path"))).equals(required("fixture.sha256")), "Fixture hash mismatch before start");
            trace("ENABLED", Map.of("case", required("case"), "capacity", capacity, "customId", custom.getId(),
                  "apiLevel", PluginApiLevel.CURRENT,
                  "aiSpectator", spectatorEnabled ? "STRICT_REQUESTED" : "NOT_COVERED", "clientAcknowledgement", false));
            automation = value.getRoomAutomation();
            lobby = automation.getLobbyAutomation();
            subscription = automation.subscribe(this::observe);
        } catch (Throwable error) {
            fail(error);
        }
    }

    private void observe(AutomationSnapshot snapshot) {
        if (failed || passed) return;
        try {
            require(System.nanoTime() < deadline, "Probe wall-clock deadline expired at step " + step);
            receipts();
            if (snapshot.getScope().getPhase() == RoomPhase.IN_MATCH) {
                require(startSent, "Room started before Python verified the real ModSync manifest");
                inMatch();
                return;
            }
            require(snapshot.getScope().getPhase() == RoomPhase.LOBBY, "Unexpected phase " + snapshot.getScope().getPhase());
            LobbyState state = state(snapshot);
            require(Objects.equals(state.getSettings().getCapacity(), capacity), "Lobby capacity mismatch");
            if (pending != null) {
                var lookup = lobby.operation(pending);
                require(lookup instanceof LobbyPlanLookup.Available, "Operation query unavailable: " + lookup);
                var operation = ((LobbyPlanLookup.Available) lookup).getOperation();
                require(operation.getId().equals(pending), "Operation identity changed");
                if (operation.getStatus() == LobbyPlanStatus.PENDING || operation.getStatus() == LobbyPlanStatus.RUNNING) return;
                List<Map<String, Object>> changes = new ArrayList<>();
                for (var change : operation.getChanges()) {
                    changes.add(Map.of("index", change.getIndex(), "status", change.getStatus().name(),
                                       "code", change.getCode(), "affectedMembers", change.getAffectedMembers().toString()));
                }
                trace("OPERATION_TERMINAL", Map.of("key", pendingKey, "id", pending.getValue(),
                      "status", operation.getStatus().name(), "changes", changes));
                require(operation.getStatus() == LobbyPlanStatus.CONFIRMED,
                        "Operation " + pendingKey + " was " + operation.getStatus() + ": " + changes);
                require(operation.getChanges().size() == pendingChangeCount, "Missing individual change receipts");
                for (int i = 0; i < operation.getChanges().size(); i++) {
                    var change = operation.getChanges().get(i);
                    require(change.getIndex() == i && change.getStatus() == LobbyChangeStatus.CONFIRMED,
                            "Unconfirmed/unknown individual change");
                }
                state = state(snapshot); // Re-read after receipt lookup; never retain the submit snapshot.
                verifyPending.accept(state);
                operations.add(Map.of("key", pendingKey, "id", pending.getValue(), "status", "CONFIRMED",
                                      "readbackRevision", state.getRevision(), "changes", changes));
                trace("READBACK_CONFIRMED", Map.of("key", pendingKey, "members", members(state),
                                                  "map", String.valueOf(state.getSettings().getMap())));
                pending = null;
                verifyPending = null;
                step++;
            }
            advance(snapshot, state);
        } catch (Throwable error) {
            fail(error);
        }
    }

    private void receipts() {
        var batch = automation.drainExecutions();
        require(batch.getSupported(), "Public execution receipts unavailable");
        require(batch.getDroppedThroughSequence() == null, "Execution receipts were dropped");
        for (var result : batch.getResults()) {
            trace("EXECUTION", Map.of("kind", result.getKind().name(), "state", result.getState().name(), "code", result.getCode()));
            require(result.getState() != AutomationExecutionState.UNKNOWN && result.getState() != AutomationExecutionState.REJECTED,
                    "Execution failed/unknown: " + result.getKind() + "/" + result.getCode());
            if (result.getKind() == AutomationOperationKind.START) {
                require(startSent, "Unsolicited START receipt");
                startReceiptSeen = true;
            }
        }
    }

    private LobbyState state(AutomationSnapshot snapshot) {
        var result = lobby.snapshot(snapshot);
        require(result instanceof LobbyStateResult.Available, "Lobby snapshot unavailable: " + result);
        return ((LobbyStateResult.Available) result).getState();
    }

    private void advance(AutomationSnapshot snapshot, LobbyState state) throws Exception {
        switch (step) {
            case 0 -> {
                require(state.getMembers().isEmpty(), "Isolated lobby must start empty (no inherited/remote members)");
                require(state.getSupportedOperations().containsAll(List.of(LobbyOperation.ADD_AI, LobbyOperation.REMOVE_AI,
                        LobbyOperation.SWAP_PLAYERS, LobbyOperation.SET_TEAM, LobbyOperation.UPDATE_SETTINGS,
                        LobbyOperation.SET_TEAMS_LOCKED, LobbyOperation.SET_FIXED_TEAMS, LobbyOperation.SET_ALLOW_SPECTATORS)),
                        "Required official lobby operations unsupported");
                require(state.getCatalog() != null, "Real map catalog unavailable");
                for (var map : List.of(skirmish, custom)) {
                    require(!state.getCatalog().getDisabledMapTypes().contains(map.getType()) &&
                            state.getCatalog().getMaps().stream().anyMatch(option -> option.getSelection().equals(map)),
                            "Full typed map ID missing from real catalog: " + map);
                }
                submit(snapshot, state, "configure-lobby", List.of(new LobbyChange.SettingsPatch(
                        null, null, null, null, null, null, null, null, false, false, true, null, null, null)), after -> {
                    require(Boolean.FALSE.equals(after.getSettings().getTeamsLocked()), "Teams not unlocked");
                    require(Boolean.FALSE.equals(after.getSettings().getFixedTeams()), "Fixed teams still enabled");
                    require(Boolean.TRUE.equals(after.getSettings().getAllowSpectators()), "Spectator setting not read back");
                });
            }
            case 1 -> add(snapshot, state, "add-first-ai", true);
            case 2 -> add(snapshot, state, "add-second-ai", false);
            case 3 -> {
                var a = member(state, first); var b = member(state, second);
                int aSlot = a.getSlot(), bSlot = b.getSlot();
                Integer aTeam = a.getTeam(), bTeam = b.getTeam();
                submit(snapshot, state, "explicit-swap", List.of(new LobbyChange.SwapPlayers(a.getRef(), b.getRef())), after -> {
                    var nextA = member(after, first); var nextB = member(after, second);
                    require(nextA.getSlot() == bSlot && nextB.getSlot() == aSlot, "Stable AI identities did not exchange slots");
                    require(Objects.equals(aTeam, nextA.getTeam()) && Objects.equals(bTeam, nextB.getTeam()), "Swap unexpectedly changed teams");
                    require(ai(after).size() == 2, "Swap changed membership");
                });
            }
            case 4 -> {
                var a = member(state, first); var b = member(state, second);
                int aTeam = Objects.equals(a.getTeam(), 2) ? 3 : 2;
                int bTeam = Objects.equals(b.getTeam(), 4) ? 5 : 4;
                submit(snapshot, state, "explicit-team-change", List.of(new LobbyChange.SetTeam(a.getRef(), aTeam),
                        new LobbyChange.SetTeam(b.getRef(), bTeam)), after -> {
                    require(Objects.equals(member(after, first).getTeam(), aTeam) && Objects.equals(member(after, second).getTeam(), bTeam),
                            "Explicit teams did not read back");
                });
            }
            case 5 -> {
                removed = first;
                submit(snapshot, state, "remove-first-ai", List.of(new LobbyChange.RemoveAi(member(state, removed).getRef())), after -> {
                    require(after.getMembers().stream().noneMatch(removed::matches), "Removed AI incarnation still present");
                    require(ai(after).size() == 1, "AI removal count mismatch");
                    member(after, second);
                });
            }
            case 6 -> add(snapshot, state, "replacement-ai", true);
            case 7 -> {
                if (!spectatorEnabled) {
                    trace("NOT_COVERED", Map.of("feature", "AI spectator roundtrip", "reason",
                          "The API has no AI-specific support flag; official115 AI observation enumerates ordinary slots only"));
                    step = 9;
                    return;
                }
                require(state.getSupportedOperations().contains(LobbyOperation.MOVE_PLAYER), "Strict requested spectator move unsupported");
                int oldSlot = member(state, first).getSlot();
                int team = member(state, first).getTeam() == null ? oldSlot % 2 : member(state, first).getTeam();
                playingSlots.clear();
                playingSlots.put(oldSlot, team);
                // null team is required on spectator entry. A missing incarnation fails, never skips.
                submit(snapshot, state, "ai-enter-spectator", List.of(new LobbyChange.Move(member(state, first).getRef(), null, null)), after -> {
                    require(Boolean.TRUE.equals(member(after, first).getSpectator()), "AI spectator not observable under its stable identity");
                    require(after.getMembers().stream().noneMatch(m -> m.getSlot() == oldSlot), "Former playing slot was not vacated");
                });
            }
            case 8 -> {
                int slot = playingSlots.keySet().iterator().next();
                int team = playingSlots.get(slot);
                require(state.getMembers().stream().noneMatch(m -> m.getSlot() == slot), "Spectator return destination occupied");
                submit(snapshot, state, "ai-return-from-spectator", List.of(new LobbyChange.Move(member(state, first).getRef(), slot, team)), after -> {
                    var a = member(after, first);
                    require(a.getSlot() == slot && Boolean.FALSE.equals(a.getSpectator()) && Objects.equals(a.getTeam(), team),
                            "AI failed explicit return to its empty slot/team");
                });
            }
            case 9 -> {
                var a = member(state, first); var b = member(state, second);
                // The unchanged official [p2] fixture starts ordinary slots 0 and 1.
                require(Set.of(a.getSlot(), b.getSlot()).equals(Set.of(0, 1)), "Two-player fixture requires AI slots 0/1");
                submit(snapshot, state, "final-opposing-teams", List.of(new LobbyChange.SetTeam(a.getRef(), 0),
                        new LobbyChange.SetTeam(b.getRef(), 1)), after -> {
                    require(Objects.equals(member(after, first).getTeam(), 0) && Objects.equals(member(after, second).getTeam(), 1),
                            "Final opposing teams not confirmed");
                });
            }
            case 10 -> select(snapshot, state, "map-1-skirmish", skirmish);
            case 11 -> select(snapshot, state, "map-2-custom", custom);
            case 12 -> select(snapshot, state, "map-3-skirmish", skirmish);
            case 13 -> select(snapshot, state, "map-4-custom", custom);
            case 14 -> gatedStart(snapshot, state);
            default -> throw new IllegalStateException("Unexpected step " + step);
        }
    }

    private void add(AutomationSnapshot snapshot, LobbyState state, String key, boolean assignFirst) {
        Set<MemberKey> old = new HashSet<>();
        state.getMembers().forEach(m -> old.add(MemberKey.of(m)));
        submit(snapshot, state, key, List.of(LobbyChange.AddAi.INSTANCE), after -> {
            var added = after.getMembers().stream().filter(m -> !old.contains(MemberKey.of(m))).toList();
            require(added.size() == 1 && after.getMembers().size() == old.size() + 1, "AI addition count mismatch");
            var member = added.get(0);
            require(Boolean.TRUE.equals(member.getAi()) && !member.getRemoteHuman() && member.getConnected()
                    && Boolean.FALSE.equals(member.getSpectator()), "New member is not a connected playing AI");
            require(old.stream().allMatch(k -> after.getMembers().stream().anyMatch(k::matches)), "AI addition replaced an existing incarnation");
            var identity = MemberKey.of(member);
            if (removed != null) require(!removed.equals(identity), "Removed AI identity was reused");
            if (assignFirst) first = identity; else second = identity;
        });
    }

    private void select(AutomationSnapshot snapshot, LobbyState state, String key, LobbyMapSelection selection) {
        submit(snapshot, state, key, List.of(new LobbyChange.SettingsPatch(selection,
                null, null, null, null, null, null, null, null, null, null, null, null, null)), after -> {
            mapEquals(after, selection);
            mapReadbacks.add(Map.of("key", key, "type", selection.getType().name(), "id", selection.getId(),
                                    "revision", after.getRevision(), "status", "CONFIRMED"));
        });
    }

    private void submit(AutomationSnapshot snapshot, LobbyState state, String key, List<LobbyChange> changes,
                        Consumer<LobbyState> verifier) {
        require(pending == null && !startSent, "Overlapping writes/start");
        var response = lobby.submit(snapshot, key, new LobbyPlan(state.getRevision(), changes));
        require(response instanceof LobbyPlanSubmission.Accepted, "Plan rejected at admission: " + key + ": " + response);
        pending = ((LobbyPlanSubmission.Accepted) response).getId();
        pendingKey = key;
        pendingChangeCount = changes.size();
        verifyPending = verifier;
        trace("SUBMIT_ACCEPTED_NOT_SUCCESS", Map.of("key", key, "id", pending.getValue(), "revision", state.getRevision()));
    }

    private void gatedStart(AutomationSnapshot snapshot, LobbyState state) throws Exception {
        mapEquals(state, custom);
        require(mapReadbacks.size() == 4, "Incomplete SKIRMISH/CUSTOM map loop");
        require(ai(state).size() == 2 && state.getMembers().size() == 2, "Final lobby must contain only two AI");
        var a = member(state, first); var b = member(state, second);
        require(Boolean.FALSE.equals(a.getSpectator()) && Boolean.FALSE.equals(b.getSpectator()), "Final AI is a spectator");
        require(Objects.equals(a.getTeam(), 0) && Objects.equals(b.getTeam(), 1), "Final AI teams changed");
        if (!gateWritten) {
            playingSlots = new LinkedHashMap<>();
            playingSlots.put(a.getSlot(), a.getTeam());
            playingSlots.put(b.getSlot(), b.getTeam());
            write("gate-request.json", Map.of("status", "WAITING_FOR_MANIFEST", "caseNonce", required("case.nonce"),
                  "mapType", "CUSTOM", "mapId", custom.getId(), "fixtureSha256", required("fixture.sha256"),
                  "members", members(state), "mapReadbacks", mapReadbacks));
            gateWritten = true;
        }
        if (startSent || !Files.isRegularFile(data.resolve("manifest-verified.properties"))) return;
        Properties gate = properties(data.resolve("manifest-verified.properties"));
        require("VERIFIED".equals(gate.getProperty("status")), "Manifest gate not verified");
        require(required("case.nonce").equals(gate.getProperty("case.nonce")), "Manifest gate nonce mismatch");
        require(custom.getId().equals(gate.getProperty("custom.id")), "Manifest gate CUSTOM ID mismatch");
        require(required("fixture.sha256").equals(gate.getProperty("fixture.sha256")), "Manifest gate fixture hash mismatch");
        require(hash(data.resolve("manifest-proof.json")).equals(gate.getProperty("proof.sha256")), "Manifest proof digest mismatch");
        require(gate.getProperty("room.key", "").startsWith("sid:"), "Missing real ModSync room key");
        require(("explicit-mod".equals(required("case")) ? "1" : "0").equals(gate.getProperty("mod.count")), "Wrong verified Mod count");
        require(hash(Path.of(required("fixture.path"))).equals(required("fixture.sha256")), "CUSTOM fixture changed before start");
        var result = automation.requestStart(snapshot);
        require(result == RoomStartResult.ACCEPTED, "Start admission rejected: " + result);
        startSent = true;
        trace("START_ACCEPTED_NOT_SUCCESS", Map.of("mapType", "CUSTOM", "mapId", custom.getId(), "manifestProofVerified", true));
    }

    private void inMatch() throws Exception {
        var read = context.getRoomView().snapshot();
        require(read instanceof RoomViewResult.Available, "Room view unavailable in match: " + read);
        var view = ((RoomViewResult.Available) read).getSnapshot();
        require(view.getScope().getPhase() == RoomPhase.IN_MATCH, "Room view not IN_MATCH");
        var roster = view.getRoster();
        if (roster == null || roster.getState() == RosterState.COLLECTING) return;
        require(roster.getState() == RosterState.READY, "Roster not READY: " + roster.getState() + ": " + roster.getProblems());
        require(view.getCurrentMatch() != null && view.getCurrentMatch().equals(roster.getMatch()), "Logical match/roster mismatch");
        if (matchRef == null) matchRef = view.getCurrentMatch();
        require(matchRef.equals(view.getCurrentMatch()), "Match changed during validation");
        require(roster.getEntries().size() == 2, "Match roster size differs from two AI");
        Set<Integer> slots = new HashSet<>();
        for (var entry : roster.getEntries()) {
            require(Boolean.TRUE.equals(entry.getAi()) && !entry.getRemoteHuman() && Boolean.FALSE.equals(entry.getSpectator()),
                    "Match roster has a nonplaying/non-AI/unknown member");
            require(slots.add(entry.getSlotAtStart()) && Objects.equals(playingSlots.get(entry.getSlotAtStart()), entry.getTeamAtStart()),
                    "Start roster slot/team differs from confirmed lobby");
        }
        require(slots.equals(playingSlots.keySet()), "Start roster dropped a playing slot");
        long now = System.nanoTime();
        if (now < nextUnitRead) return;
        nextUnitRead = now + 400_000_000L;
        var result = context.getGameplay().readUnits(new UnitQuery(null, null, false, false, false, false, 2048, null, null));
        if (result instanceof UnitQueryResult.Rejected rejected && rejected.getReason() == UnitGameplayFailure.NOT_READY) return;
        require(result instanceof UnitQueryResult.Available, "Public unit read unavailable (no reflection fallback): " + result);
        var units = ((UnitQueryResult.Available) result).getSnapshot();
        if (gameplayContext == null) gameplayContext = units.getContext();
        require(gameplayContext.equals(units.getContext()), "Gameplay context changed during tick verification");
        require(units.getTick() >= 0 && units.getTick() >= lastTick, "Simulation tick regressed");
        if (units.getTick() == lastTick) return;
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (var slot : playingSlots.entrySet()) {
            int count = 0;
            for (var unit : units.getUnits()) {
                if (Objects.equals(unit.getOwnerSlot(), slot.getKey()) && !unit.getDead() && unit.getHp() > 0) {
                    require(Objects.equals(unit.getTeam(), slot.getValue()), "Living unit team differs from owner lobby team");
                    count++;
                }
            }
            require(count > 0, "No actual living units for AI owner slot " + slot.getKey());
            counts.put(slot.getKey().toString(), count);
        }
        lastTick = units.getTick();
        gameTicks.add(lastTick);
        aliveUnitsBySlot.clear();
        aliveUnitsBySlot.putAll(counts);
        trace("MATCH_RUNNING_SAMPLE", Map.of("tick", lastTick, "aliveUnitsBySlot", counts, "context", gameplayContext.toString()));
        if (gameTicks.size() < 3) return;
        require(startReceiptSeen, "No public start execution receipt despite match facts");
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("status", "PASS"); report.put("mapType", "CUSTOM"); report.put("mapId", custom.getId());
        report.put("rosterState", "READY"); report.put("aiCount", 2); report.put("capacity", capacity);
        report.put("gameTicks", gameTicks); report.put("aliveUnitsBySlot", aliveUnitsBySlot);
        report.put("operations", operations); report.put("mapReadbacks", mapReadbacks);
        report.put("aiSpectator", spectatorEnabled ? "CONFIRMED" : "NOT_COVERED");
        report.put("returnToLobbyRematch", "NOT_COVERED"); report.put("clientAcknowledgement", false);
        report.put("scope", "Server-side real CUSTOM map load, two-AI READY, living units and increasing simulation ticks only");
        write("PASS.json", report);
        passed = true;
    }

    private List<LobbyMemberState> ai(LobbyState state) {
        require(state.getMembers().stream().allMatch(m -> Boolean.TRUE.equals(m.getAi()) && !m.getRemoteHuman()),
                "Unexpected human/unknown member in isolated home");
        return state.getMembers();
    }

    private LobbyMemberState member(LobbyState state, MemberKey key) {
        require(key != null, "No saved member identity");
        var found = state.getMembers().stream().filter(key::matches).toList();
        require(found.size() == 1, "Stable member missing/ambiguous: " + key);
        require(Boolean.TRUE.equals(found.get(0).getAi()) && found.get(0).getConnected(), "Stable AI no longer connected");
        return found.get(0);
    }

    private void mapEquals(LobbyState state, LobbyMapSelection expected) {
        var actual = state.getSettings().getMap();
        require(actual != null && actual.getType() == expected.getType() && actual.getId().equals(expected.getId()),
                "Typed full map ID readback mismatch; expected " + expected + ", got " + actual);
    }

    private List<Map<String, Object>> members(LobbyState state) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (var m : state.getMembers()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", m.getId()); item.put("joinSequence", m.getJoinSequence()); item.put("slot", m.getSlot());
            item.put("team", m.getTeam()); item.put("ai", m.getAi()); item.put("spectator", m.getSpectator());
            result.add(item);
        }
        return result;
    }

    private String required(String key) {
        String value = config.getProperty(key);
        require(value != null && !value.isBlank(), "Missing probe property " + key);
        return value;
    }

    private static Properties properties(Path path) throws IOException {
        Properties value = new Properties();
        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) { value.load(reader); }
        return value;
    }

    private static String hash(Path path) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536]; int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private void trace(String event, Map<String, ?> detail) {
        try {
            Files.writeString(data.resolve("trace.jsonl"), json(Map.of("event", event, "step", step, "detail", detail)) + "\n",
                              StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException error) { throw new IllegalStateException("Cannot write trace evidence", error); }
    }

    private void write(String file, Object value) throws IOException {
        Path destination = data.resolve(file), temporary = data.resolve(file + ".tmp");
        Files.writeString(temporary, json(value) + "\n", StandardCharsets.UTF_8);
        try { Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException error) { Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING); }
    }

    private void fail(Throwable error) {
        failed = true;
        try {
            StringWriter stack = new StringWriter();
            error.printStackTrace(new PrintWriter(stack));
            write("FAIL.json", Map.of("status", "FAIL", "step", step, "error", error.toString(), "stack", stack.toString(),
                  "operation", pendingKey == null ? "none" : pendingKey, "clientAcknowledgement", false));
        } catch (Throwable writing) {
            System.err.println("BasicRoomFeaturesProbe FAIL (evidence write failed): " + error + "; " + writing);
        }
    }

    /** Small JDK-only JSON emitter, not a host/Gson/Kotlin dependency. */
    private static String json(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        if (value instanceof Map<?, ?> map) {
            StringJoiner joined = new StringJoiner(",", "{", "}");
            map.forEach((key, item) -> joined.add(json(String.valueOf(key)) + ":" + json(item)));
            return joined.toString();
        }
        if (value instanceof Iterable<?> list) {
            StringJoiner joined = new StringJoiner(",", "[", "]");
            list.forEach(item -> joined.add(json(item)));
            return joined.toString();
        }
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toString().toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> { if (c < 32) out.append(String.format("\\u%04x", (int) c)); else out.append(c); }
            }
        }
        return out.append('"').toString();
    }

    @Override public void onDisable() {
        if (subscription != null) subscription.close();
    }
}
