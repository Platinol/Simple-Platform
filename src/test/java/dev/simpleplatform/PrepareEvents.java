package dev.simpleplatform;

import com.google.common.io.ByteStreams;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import net.minecraftforge.fml.common.asm.transformers.EventSubscriptionTransformer;

/** Apply Forge's standard event transformation for the headless test JVM. */
public final class PrepareEvents {
    public static void main(String[] args) throws Exception {
        EventSubscriptionTransformer transformer = new EventSubscriptionTransformer();
        for (String suffix : new String[]{"", "$ServerTickEvent"}) {
            String name = "net.minecraftforge.fml.common.gameevent.TickEvent" + suffix;
            String resource = name.replace('.', '/') + ".class";
            Path path = Paths.get("events", resource);
            Files.createDirectories(path.getParent());
            try (InputStream input = PrepareEvents.class.getResourceAsStream("/" + resource)) {
                Files.write(path, transformer.transform(name, name, ByteStreams.toByteArray(input)));
            }
        }
    }
}
