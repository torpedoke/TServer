TServer Search Withdraw example plugin package

This example game mode is not an official built-in plugin and is not part of the default TServer distribution.

1. Put the three JAR files into the target server's plugins directory.
2. Enable mods.enabled=<required mod id> in config/server.properties.
3. If a plugin descriptor declares requires-mods, every declared Mod must also be enabled.
   Otherwise the plugin remains disabled with diagnostic code REQUIRES_MODS.
4. Restart the server after changing plugins or enabled Mods.
