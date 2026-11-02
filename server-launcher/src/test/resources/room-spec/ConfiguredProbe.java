package independent;

import java.nio.file.*;
import java.util.*;
import tserver.api.*;
import tserver.api.policy.*;
import tserver.api.room.*;
import tserver.room.*;

/** Compiled independently with public API artifacts only by the launcher acceptance test. */
public final class ConfiguredProbe implements Plugin, RoomComponentContributor {
    private static final RoomCapabilityKey<Runnable> SIGNAL = new RoomCapabilityKey<>(new RoomCapabilityId("probe.signal", 1), Runnable.class);
    private Path data;
    private boolean componentStarted;
    private boolean admissionDuringStart;
    public void registerRoomComponents(PluginRoomComponentRegistrar registrar) {
        registrar.register(new RoomComponentDefinition(new RoomComponentId("probe.signal"), Set.of(SIGNAL), Set.of(), Set.of(), true), room -> new RoomComponent() {
            public void start(RoomComponentContext context) {
                componentStarted = true;
                admissionDuringStart = context.isAdmissionOpen();
                context.publish(SIGNAL, () -> mark("signal"));
            }
            public void close(RoomCleanupContext context) { mark("component-close"); }
        });
    }
    public void onEnable(PluginContext context) {
        data = context.getDataDirectory();
        mark("enable:" + componentStarted + ":" + admissionDuringStart);
        if (Files.exists(data.resolve("fail-enable"))) throw new IllegalStateException("requested enable failure");
        if (!Files.exists(data.resolve("skip-policy"))) {
            context.getPolicies().registerController("pick", facts -> ControllerDecision.UseDefault.INSTANCE);
        }
        context.getResources().own(() -> mark("resource-close"));
        RoomCapabilityLookup<Runnable> found = context.getRoomCapabilities().find(SIGNAL);
        if (found instanceof RoomCapabilityLookup.Available) {
            ((RoomCapabilityLookup.Available<Runnable>) found).getCapability().run();
        }
    }
    public void onDisable() { mark("disable"); }
    private void mark(String event) {
        if (data == null) return;
        try { Files.writeString(data.resolve("events.txt"), event + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (java.io.IOException failure) { throw new RuntimeException(failure); }
    }
}
