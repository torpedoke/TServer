package tserver.runtime.room

import tserver.api.Plugin
import tserver.api.PluginApiLevel
import tserver.room.RoomRef
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

/** Like UnifiedSdkPluginJar: javac sees public API, room-contract and stdlib, never runtime. */
internal object ExtensionCompositionSdkPlugins {
    fun write(directory: Path, presentation: Boolean = false) {
        Files.createDirectories(directory)
        val scratch = Files.createTempDirectory(directory.parent, "extension-composition-javac-")
        val source = scratch.resolve("ExtensionCompositionPlugin.java")
        Files.writeString(source, if (presentation) PRESENTATION_SOURCE else SOURCE)
        val classes = Files.createDirectories(scratch.resolve("classes"))
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "SDK fixture requires a JDK" }
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, null, Charsets.UTF_8).use { manager ->
            val classpath = listOf(Plugin::class.java, RoomRef::class.java, Unit::class.java)
                .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
                .distinct().joinToString(File.pathSeparator)
            check(compiler.getTask(null, manager, diagnostics,
                listOf("-encoding", "UTF-8", "-proc:none", "-classpath", classpath, "-d", classes.toString()),
                null, manager.getJavaFileObjects(source.toFile())).call()) { diagnostics.diagnostics.joinToString("\n") }
        }
        val apiVersion = if (presentation) 8 else PluginApiLevel.CURRENT
        val requiredCapabilities = if (presentation) "core.room.presentation" else "core.room.policies,core.io,core.services"
        for (id in listOf("alpha", "beta")) {
            JarOutputStream(Files.newOutputStream(directory.resolve("$id.jar"))).use { jar ->
                jar.putNextEntry(JarEntry("tserver-plugin.properties"))
                jar.write("""
                    id=$id
                    name=Independent extension composition probe
                    version=1
                    author=Tests
                    api-version=$apiVersion
                    main=independent.ExtensionCompositionPlugin
                    host-capabilities.required=$requiredCapabilities
                """.trimIndent().toByteArray(Charsets.UTF_8))
                if (presentation) jar.write("\nroom.presentation.providers.welcome=$id:welcome,$id:unused\n".toByteArray(Charsets.UTF_8))
                jar.closeEntry()
                Files.walk(classes).use { paths ->
                    paths.filter { Files.isRegularFile(it) }.forEach { file ->
                        jar.putNextEntry(JarEntry(classes.relativize(file).toString().replace(File.separatorChar, '/')))
                        Files.copy(file, jar)
                        jar.closeEntry()
                    }
                }
            }
        }
    }

    /** API 8 consumer compiled against the same public-only classpath as the C/E service fixture. */
    private val PRESENTATION_SOURCE = """
        package independent;
        import java.nio.file.*;
        import java.util.UUID;
        import tserver.api.*;
        import tserver.api.presentation.*;
        public final class ExtensionCompositionPlugin implements Plugin {
            private String key;
            private int calls, unusedCalls;
            private void put(String suffix, Object value) { System.getProperties().put(key + suffix, value); }
            public void onEnable(PluginContext context) {
                String owner = context.getDataDirectory().getFileName().toString();
                key = context.getDataDirectory().toAbsolutePath().normalize().toString() + ".extension.";
                put("context", context); put("loader", getClass().getClassLoader());
                put("instance", UUID.randomUUID().toString()); put("calls", 0); put("unusedCalls", 0);
                if (!Files.exists(context.getDataDirectory().resolve("skip-registration"))) {
                    context.getPresentation().register(PresentationSlot.WELCOME, "unused", notice -> {
                        put("unusedCalls", ++unusedCalls);
                        return new PresentationOutput("api8-unused-" + owner, MessageColor.DEFAULT);
                    });
                    context.getPresentation().register(PresentationSlot.WELCOME, "welcome", notice -> {
                        if (!(notice instanceof PresentationNotice.Welcome)) throw new IllegalStateException("Wrong slot notice");
                        put("calls", ++calls);
                        return new PresentationOutput("api8-sdk-welcome-" + owner, MessageColor.DEFAULT);
                    });
                }
                put("enabled", true);
            }
            public void onDisable() { put("disabled", true); }
        }
    """.trimIndent()

    private val SOURCE = """
        package independent;
        import java.nio.file.*;
        import java.util.*;
        import java.util.function.Consumer;
        import tserver.api.*;
        import tserver.api.policy.*;
        import tserver.api.io.*;
        import tserver.api.service.*;
        public final class ExtensionCompositionPlugin implements Plugin {
            private PluginContext context;
            private String key, owner, peer, publication;
            private String mode = "assign";
            private Registration controller, published;
            private PluginService handle;
            private PluginServiceId requested;
            private CallbackTarget target;
            private int epoch;
            private final String instance = UUID.randomUUID().toString();
            private final List<IoResult> results = new ArrayList<>();
            private int decisions, handled;
            private void put(String suffix, Object value) {
                if (value == null) System.getProperties().remove(key + suffix);
                else System.getProperties().put(key + suffix, value);
            }
            private String setting(String name, String fallback) {
                try { Path file = context.getDataDirectory().resolve(name);
                    return Files.exists(file) ? Files.readString(file).trim() : fallback;
                } catch (java.io.IOException e) { throw new RuntimeException(e); }
            }
            public void onEnable(PluginContext context) {
                this.context = context;
                owner = context.getDataDirectory().getFileName().toString();
                peer = owner.equals("alpha") ? "beta" : "alpha";
                key = context.getDataDirectory().toAbsolutePath().normalize().toString() + ".extension.";
                publication = setting("publication", owner + ".echo");
                put("context", context); put("loader", getClass().getClassLoader()); put("instance", instance);
                put("decisions", 0); put("handled", 0); put("results", results);
                target = ((CallbackTargetResult.Captured) context.getIo().getTargets().currentRoom()).getTarget();
                put("target", target);
                controller = context.getPolicies().registerController("pick", facts -> {
                    put("decisions", ++decisions);
                    put("connections", facts.getConnections().stream().map(c -> c.getPlayerId())
                        .collect(java.util.stream.Collectors.toList()));
                    if (mode.equals("throw")) throw new IllegalStateException("fixture policy failure");
                    if (mode.equals("default")) return ControllerDecision.UseDefault.INSTANCE;
                    String player = owner + "-player";
                    boolean connected = facts.getConnections().stream().anyMatch(c -> c.getPlayerId().equals(player));
                    return connected ? new ControllerDecision.Assign(player) : ControllerDecision.UseDefault.INSTANCE;
                });
                publish();
                put("action", (Consumer<String>) this::action);
                put("enabled", true);
            }
            private void publish() {
                final int generation = ++epoch;
                published = context.getServices().publish(new PluginServiceId(publication, 1), (call, reply) -> {
                    put("handled", ++handled);
                    if (!reply.getCallerId().equals(peer)) { reply.complete(new IoValue.Text("denied")); return; }
                    IoValue.Record record = (IoValue.Record) call.getPayload();
                    IoValue.Text text = (IoValue.Text) record.getValues().get("text");
                    reply.complete(new IoValue.Record(Map.of("text", text, "caller", new IoValue.Text(reply.getCallerId()),
                        "provider", new IoValue.Text(instance), "epoch", new IoValue.Number(generation))));
                });
                put("registration", published);
            }
            private void action(String action) {
                switch (action) {
                    case "default": mode = "default"; break;
                    case "assign": mode = "assign"; break;
                    case "throw": mode = "throw"; break;
                    case "release-controller": controller.close(); break;
                    case "revoke": published.close(); break;
                    case "publish": publish(); break;
                    case "find":
                    case "find-v2":
                        requested = new PluginServiceId(setting("peer-service", peer + ".echo"), action.equals("find") ? 1 : 2);
                        handle = context.getServices().find(requested);
                        put("handle", handle); put("found", handle != null); break;
                    case "request":
                        if (handle == null) throw new IllegalStateException("No discovered handle");
                        IoValue.Record payload = new IoValue.Record(Map.of("text", new IoValue.Text("hello"),
                            "callerId", new IoValue.Text(setting("claimed-caller", "forged-owner"))));
                        put("submission", handle.request(new PluginServiceCall(requested, "echo", payload),
                            target.<IoResult>sink(results::add), new IoOptions(5000L, 4096))); break;
                    case "foreign-publish":
                        try { context.getServices().publish(new PluginServiceId(peer + ".forged", 1), (call, reply) -> {});
                            put("foreignDenied", false);
                        } catch (IllegalStateException denied) { put("foreignDenied", true); } break;
                    default: throw new IllegalArgumentException(action);
                }
            }
            public void onDisable() { put("disabled", true); }
        }
    """.trimIndent()
}
