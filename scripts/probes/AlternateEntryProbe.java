package example.probe;

import java.util.Set;
import tserver.api.Plugin;
import tserver.api.PluginContext;
import tserver.api.room.*;
import tserver.room.RoomComponentId;

/** An independent entry policy that routes directly to practice without asking for a room number. */
public final class AlternateEntryProbe implements Plugin, RoomComponentContributor {
    public void onEnable(PluginContext context) {}
    public void onDisable() {}

    public void registerRoomComponents(PluginRoomComponentRegistrar registrar) {
        var contracts = StandardRoomCapabilityContracts.INSTANCE;
        var definition = new RoomComponentDefinition(new RoomComponentId("entry-choice-probe.practice"),
            Set.of(), Set.of(contracts.getCONNECTION(), contracts.getENTRY_ROUTING()), Set.of(), true);
        registrar.register(definition, room -> new RoomComponent() {
            private RoomConnectionCapability connections;
            private RoomEntryRoutingCapability routing;

            public void start(RoomComponentContext context) {
                connections = context.require(contracts.getCONNECTION());
                routing = context.require(contracts.getENTRY_ROUTING());
            }

            public void step() {
                var live = connections.connections();
                if (live == null) return;
                for (var ref : live) {
                    if (routing.state(ref) == RoomEntryRouteState.Idle.INSTANCE)
                        routing.routePool(ref, "practice");
                }
            }

            public void close(RoomCleanupContext context) {}
            public void close() {}
        });
    }
}
