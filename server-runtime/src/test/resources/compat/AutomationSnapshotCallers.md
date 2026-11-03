# Frozen AutomationSnapshot JVM callers

These resources are data, not test-time compilations. Never regenerate them with
an updated SDK to make compatibility tests pass. No SDK or runtime implementation
classes are bundled. `FrozenAutomationSnapshotCompatibilityTest` checks the JAR
hashes and loads the caller classes child-first, while resolving SDK/host classes
from the current test classpath.

## Pre-controller Java caller

`pre-controller-snapshot-caller.jar` contains the unchanged `FrozenSnapshotCopy.class`
from `.testlab/commit-maker-pr-20261103/abi-probe/frozen/`. The supplied
`probe-abi.py` compiled that caller against the actual two-field origin/master
baseline; its recorded results pass on that baseline and fail with NoSuchMethodError
on PR47 at `copy(MessageScope, List)`. This change only packages the existing bytes.

- Class SHA-256: 145b40f159a9281c0c0aa752ed955a4b0eade1563e2783b1a656276c83886f06
- JAR SHA-256: 6bfdb45e70c73cc60ce99fb4eebc18384e1fef7c51dc818b91e1770966fea8d0
- Calls `(MessageScope, List)` constructor and `copy(MessageScope, List)` directly.
- Original source:

```java
import tserver.api.*;
import java.util.*;
public class FrozenSnapshotCopy {
  public static void main(String[] args) {
    var snapshot = new AutomationSnapshot(new MessageScope("s", "i", 0, RoomPhase.LOBBY), List.of());
    System.out.println(snapshot.copy(snapshot.getScope(), snapshot.getPlayers()));
  }
}
```

## API11 Kotlin callers, before PR47 merge resolution

`api11-automation-snapshot-callers.jar` freezes existing pre-merge compiled output
from the 04ccc66 working tree on 2026-11-03. No compiler/build was run to obtain it.
`javap -s` on the existing SDK confirmed controller is the third constructor/copy
argument and that the original synthetic constructor and copy$default are present.

- Existing SDK `server-api/build/libs/server-api-0.1.0.jar` SHA-256:
  e74b04520f2ccc49210a763bb06718054836ab967be4fd4932c9d12ea47dba64
- Caller JAR SHA-256: 700c6bcfaeb485e302f4c2edca3708dca5dd8af53faff75ff26f80455bfc6a4c
- `tserver/api/LobbyCapabilitiesTest.class` SHA-256:
  d10ad184691d9de0fced2fa0a088fd2cad27131a2b34057b7b5b8ba0002df7a8
- `tserver/runtime/room/PluginRoomAutomationAdapterTest.class` SHA-256:
  5afd1770a1292c1db0ecdcdbed038047a7cd4227dce56b813d50b23f95ca2cf4

The first caller executes the original `AutomationSnapshot(scope, players)` Kotlin
call, whose bytecode invokes `(MessageScope, List, String, int, DefaultConstructorMarker)`.
The second executes only the original static callback for the first adapter test:
`retained = snapshot; requestStart(snapshot.copy()); requestStart(snapshot); requestStart(snapshot)`.
Its bytecode invokes the original controller-aware `copy$default` with mask 7.
The rest of that frozen runtime test must not run: its host-internal GameSession
constructor is not an SDK ABI commitment. Existing API6/7/9/10 plugin JAR integration
tests remain unchanged and continue covering their production loader paths.

`AutomationSnapshotCompatibilityTest` additionally resolves all old constructor,
component3, copy and synthetic default descriptors (including the two-field mask),
and documents the additive fact semantics: controller stays in the data-class
value, while copies reset syncPending to 0 and cannot acquire observation authority.
