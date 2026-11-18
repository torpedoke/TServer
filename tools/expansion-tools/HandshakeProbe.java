import java.lang.reflect.Method;

/** Test-only helper: use the supplied official engine's own handshake hashes, never guessed constants. */
public final class HandshakeProbe {
    public static void main(String[] args) throws Exception {
        Class<?> network = Class.forName("com.corrodinggames.rts.gameFramework.j.ad");
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        var singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        Object unsafe = singleton.get(null);
        Object engine = unsafeClass.getMethod("allocateInstance", Class.class).invoke(unsafe,
            Class.forName("com.corrodinggames.rts.game.i"));
        var engineSingleton = Class.forName("com.corrodinggames.rts.gameFramework.l").getDeclaredField("al");
        engineSingleton.setAccessible(true);
        engineSingleton.set(null, engine);
        Object value = unsafeClass.getMethod("allocateInstance", Class.class).invoke(unsafe, network);
        network.getField("ay").set(value, Class.forName("com.corrodinggames.rts.gameFramework.j.ah").getConstructor().newInstance());
        String one = (String) network.getMethod("g", int.class).invoke(value, Integer.parseInt(args[0]));
        String two = (String) network.getMethod("h", int.class).invoke(value, Integer.parseInt(args[1]));
        System.out.println("HASH1=" + java.util.Base64.getEncoder().encodeToString(one.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        System.out.println("HASH2=" + java.util.Base64.getEncoder().encodeToString(two.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
