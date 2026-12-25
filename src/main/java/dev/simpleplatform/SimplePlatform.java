package dev.simpleplatform;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppedEvent;

@Mod(modid = "simpleplatform", name = "Simple Platform", version = "1.1.1",
        acceptedMinecraftVersions = "[1.12.2]", acceptableRemoteVersions = "*")
public final class SimplePlatform {
    private PlatformService service;
    private PlatformConfig config = new PlatformConfig();

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        config = PlatformConfig.load(event.getSuggestedConfigurationFile());
    }

    @Mod.EventHandler
    public void start(FMLServerStartingEvent event) {
        service = new PlatformService(event.getServer(), config, System::nanoTime);
        MinecraftForge.EVENT_BUS.register(service);
        event.registerServerCommand(new PlatformCommand(service));
    }

    @Mod.EventHandler
    public void stop(FMLServerStoppedEvent event) {
        if (service != null) {
            MinecraftForge.EVENT_BUS.unregister(service);
            service.clear();
            service = null;
        }
    }
}
