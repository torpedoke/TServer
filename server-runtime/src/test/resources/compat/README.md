# Frozen API 5 plugin fixture

This JAR was compiled once on 2026-11-02 with JDK 21 against the pre-D1 SDK,
not against the current test classpath. CI must load/categorize these existing bytes;
do not rebuild it with the current SDK or update it when bumping the API baseline.

- SDK SHA-256: c473c31113a75adb10f63a3e344ec09ae97810ea8434a658d2a6378d961e7917
- JAR SHA-256: 9a607347f591f12a8d24e96f6384a13de7732dbd9a583d80d289e1ccf0f0c865
- Descriptor: api-version=5, id=legacy-api5, main=example.legacy.Api5Plugin
- Contents: descriptor + one plugin class + standard JAR manifest; no SDK classes.

The class initializer sets tserver.test.api5.initialized. onEnable references the
API-5-only MATCH_RESULT enum constant. API 6 must reject its descriptor before
initializing the class, report API_MISMATCH and the supported range, and never
attempt to invoke onEnable. This tests rejection, not compatibility with API 5.

Original source (documentation only):

```java
package example.legacy;
import tserver.api.Plugin;
import tserver.api.PluginContext;
import tserver.api.policy.AutomaticEndProtectionKind;
public final class Api5Plugin implements Plugin {
    static { System.setProperty("tserver.test.api5.initialized", "unexpected"); }
    public void onEnable(PluginContext context) {
        System.setProperty("tserver.test.api5.enabled", AutomaticEndProtectionKind.MATCH_RESULT.name());
    }
}
```

Original build: javac -encoding UTF-8 -classpath <frozen-api5-sdk.jar> -d classes Api5Plugin.java;
then package classes and the API-5 descriptor with the JDK jar tool.

# API 6 SDK-only deadline fixture

Compiled with javac using only the distributed API-6 SDK on its classpath, then
packaged without SDK/runtime/engine classes. The integration test loads these bytes
through PluginCatalog and PluginHost, explicitly selects the provider and drives
a fake backend with real-start-shaped facts. This is not a real-client or full G1 test.

- SDK SHA-256: 1847404fd837e06f79be311a5f9e9dc2c2473ac6c6b7816ef7d1c5ae5c1a3e03
- JAR SHA-256: ba14dedb60755ea99a3bd9e6f126057bcf67badced6cddfeb8f514536d270b8f
- Descriptor: id=external-deadline, api-version=6, main=example.external.DeadlinePlugin,
  host-capabilities.required=core.room.policies
- Original build: javac -encoding UTF-8 -classpath <distributed-api6-sdk.jar> -d classes DeadlinePlugin.java

```java
package example.external;
import java.time.Duration;
import tserver.api.Plugin;
import tserver.api.PluginContext;
import tserver.api.policy.AutomaticEndAction;
import tserver.api.policy.AutomaticEndDecision;
public final class DeadlinePlugin implements Plugin {
    @Override public void onEnable(PluginContext context) {
        context.getPolicies().registerAutomaticEnd("deadline", facts -> {
            Duration elapsed = facts.getMatchElapsed();
            if (elapsed == null || elapsed.compareTo(Duration.ofSeconds(30)) < 0) {
                return AutomaticEndDecision.Wait.INSTANCE;
            }
            return new AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY,
                Duration.ofSeconds(2), "deadline");
        });
    }
}
```
