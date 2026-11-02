package independent;

import tserver.api.*;
import tserver.api.presentation.*;

public final class PresentationProbe implements Plugin {
    private String prefix;
    public void onEnable(PluginContext context) {
        prefix = context.getDataDirectory().toAbsolutePath().normalize().toString();
        System.getProperties().put(prefix + ".context", context);
        System.getProperties().put(prefix + ".loader", getClass().getClassLoader());
        System.setProperty(prefix + ".calls", "0");
        if ("missing".equals(System.getProperty(prefix + ".mode"))) return;
        context.getPresentation().register(PresentationSlot.WELCOME, "welcome", notice -> {
            int calls = Integer.parseInt(System.getProperty(prefix + ".calls")) + 1;
            System.setProperty(prefix + ".calls", Integer.toString(calls));
            if ("throw".equals(System.getProperty(prefix + ".mode"))) throw new IllegalStateException("private provider detail");
            return new PresentationOutput("SDK custom welcome", MessageColor.GREEN);
        });
        context.getPresentation().register(PresentationSlot.WELCOME, "unselected", notice -> {
            throw new AssertionError("unselected callback executed");
        });
    }
    public void onDisable() {}
}
