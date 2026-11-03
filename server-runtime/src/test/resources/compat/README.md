# 历史插件 JAR：仅用于旧基线拒绝测试

API12 起不再承诺旧插件可运行。以下冻结 JAR 的历史来源和哈希保留，当前正向功能验收使用当前 SDK 独立编译；这些 JAR 不改描述符，不重新生成用来冒充兼容。

# Frozen API 5 plugin fixture

This JAR was compiled once on 2026-11-02 with JDK 21 against the pre-D1 SDK,
not against the current test classpath. CI must load/categorize these existing bytes;
do not rebuild it with the current SDK or update it when bumping the API baseline.

- SDK SHA-256: c473c31113a75adb10f63a3e344ec09ae97810ea8434a658d2a6378d961e7917
- JAR SHA-256: 9a607347f591f12a8d24e96f6384a13de7732dbd9a583d80d289e1ccf0f0c865
- Descriptor: api-version=5, id=legacy-api5, main=example.legacy.Api5Plugin
- Contents: descriptor + one plugin class + standard JAR manifest; no SDK classes.

The class initializer sets tserver.test.api5.initialized. onEnable references the
API-5-only MATCH_RESULT enum constant. API 6, API 7 and API 8 hosts must reject its descriptor before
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
packaged without SDK/runtime/engine classes. These frozen bytes are also tested
unchanged on the API-7/API-8 hosts; do not rebuild the fixture with the newer SDK. The integration test loads these bytes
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

# API 7 SDK-only admission/intent fixture

- SDK SHA-256 at compilation: 2c9c19e19f24dc5a4df2e861a646191fcbda241bcd5512b4b0ef531eb2e0bd06
- JAR SHA-256: 67efdff61d5aa23ebb6e608a7a2c138c3e79932e9be191b5da28b0ba88f6b0ca
- `api7-admission-intent-plugin.jar`: compiled with `javac -encoding UTF-8 -classpath <sdk7.jar>` only; no runtime/headless dependency, no SDK bundled.
- Production PluginCatalog/PluginHost test selects the applicant policy and intent policy, checks distinct applicant results and deferred cancellation of a protected plan. Backend and clock driver are host test fixtures, not real PC/Android clients.
- Client-declared names in this fixture are test inputs, not authentication.

```java
package example.external;
import java.time.Duration;
import tserver.api.Plugin;
import tserver.api.PluginContext;
import tserver.api.policy.*;

/** Compiled ONLY against the distributable SDK jar. Names here are test inputs, not authentication. */
public final class AdmissionIntentPlugin implements Plugin {
  @Override public void onEnable(PluginContext context) {
    context.getConnectionAdmission().register("name-rule", (facts, completion) -> {
      if (facts.getIdentity().getVerifiedSubject() != null) throw new AssertionError("invented authentication");
      completion.complete("allowed".equals(facts.getIdentity().getDeclaredName())
        ? ConnectionAdmissionDecision.Allow.INSTANCE
        : new ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY));
    });
    context.getAutomaticEndIntents().subscribe(receipt -> {
      if (receipt.getState() == AutomaticEndIntentState.PLANNED) {
        context.getAutomaticEndIntents().cancel(receipt.getIdentity().getScope(), receipt.getIdentity().getOperationKey());
      }
    });
    context.getPolicies().registerAutomaticEnd("cancel-plan", facts -> new AutomaticEndDecision.Propose(
      AutomaticEndAction.RETURN_TO_LOBBY, Duration.ofSeconds(30), "sdk7-plan"));
  }
}
```

# Frozen API 9 lobby writer fixture

Compiled once on 2026-11-03 against the actual pre-change distributed API-9 SDK, before producing the API-10 SDK. The class never references API-10 execution receipts. Do not recompile it as part of tests or upgrade it when changing the SDK.

- SDK SHA-256: 89a7c3ab0ae76e5e5144d95c0f0ece9587ead9994332ef950d8f8dd383876fa0
- Plugin JAR SHA-256: 9625dc96a9ff2b5214f6fb8f8bd36941206b98f9eb479312516c5815a93b8e09
- File: api9-lobby-writer.jar; main: example.compat.LegacyLobbyWriter; descriptor API: 9.
- Built using javac -encoding UTF-8 -proc:none with only sdk9.jar on the classpath. Source is archived beside this record as LegacyLobbyWriter.java.txt; the SDK/build evidence is in .testlab/scheduling-coordination-20261103/api9-fixture.
- Test loads these bytes using production RoomSpec and the unified host. Explicit writer configuration is required; no selection denies the old write. The unchanged consumer reads before/after submitting to demonstrate observation-stage isolation. This proves binary loading and documented migration, not unchanged synchronous read-after-write semantics.

# API 10 frozen execution consumer

Compiled once on 2026-11-03 before the API11 work, with only the actual distributed API10 SDK and JDK21 javac. Never rebuild the fixture in the compatibility test or add runtime/headless imports.

- SDK SHA-256: d9c465108af67f1eef4259a01889e867424e0a99613ecf22b4076d0fdd55a085
- Plugin SHA-256: f9c40d904e1a6a7be1bd155711f3f32614fcfa0d2b7f8dcf8e489f81677d1186
- Descriptor: frozen-api10, api-version=10; source beside this file in FrozenApi10.java.txt.
- Uses the existing automation subscription, bounded execution receipts and lobby read method; real production loader tests must use these unchanged class bytes on API11. It proves binary loading and existing method behavior, not every historic plugin or client feature.

- Packaging-only correction during API11 integration: the descriptor originally used invalid uppercase `lifecycle=ROOM`; it is now `lifecycle=room`. No class was recompiled or modified. `example/compat/FrozenApi10.class` SHA-256 remains `1bd6eadc4c94e82ed73bd17ac4777c2c6479af9b70a945a36ed8fdef7a0c9f74`. Original JAR SHA-256 was `23b5ba447938e0b9efc84f30b60d88d372a027a99e4b55ef1407ed95a73a2619`; updated JAR hash is recorded above.
