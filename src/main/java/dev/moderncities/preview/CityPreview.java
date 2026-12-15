package dev.moderncities.preview;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;

import dev.moderncities.bakeoff.DesignedCity;
import dev.moderncities.plan.CityLayout;
import dev.moderncities.plan.SiteSelector;
import dev.moderncities.world.CityWorld;
import dev.moderncities.world.CityWorldAudit;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CityPreview implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Modern Cities");

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STOPPED.register(CityWorld::close);
        CityWorldAudit.register();
        String radii = System.getProperty("moderncities.preview.radii");
        if (radii != null) {
            ServerLifecycleEvents.SERVER_STARTED.register(server -> preview(server, radii));
        }
    }

    private static void preview(MinecraftServer server, String radii) {
        StringBuilder report = new StringBuilder();
        try {
            double minLand = Double.parseDouble(System.getProperty("moderncities.preview.minLand",
                    Double.toString(SiteSelector.DEFAULT_MIN_LAND)));
            Set<Integer> requested = new LinkedHashSet<>();
            for (String radius : radii.split(",", -1)) {
                requested.add(Integer.parseInt(radius.strip()));
            }

            long seed = server.overworld().getSeed();
            VanillaTerrain vanilla = new VanillaTerrain(server.overworld());
            boolean complete = true;
            for (int radius : requested) {
                complete &= render(seed, vanilla, radius, minLand, report);
            }
            Files.writeString(Path.of("preview-report.txt"), report);
            if (complete) {
                Files.createFile(Path.of("complete"));
            }
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Could not produce city preview", exception);
        } finally {
            server.halt(false);
        }
    }

    private static boolean render(long seed, VanillaTerrain vanilla, int radius, double minLand, StringBuilder report)
            throws IOException {
        var result = DesignedCity.prepare(seed, vanilla, radius, minLand);
        var layout = result.layout();
        if (layout == null) {
            record(report, "No site qualifies for seed " + seed + " at radius " + radius);
            return false;
        }
        String filename = "seed-" + seed + "-radius-" + radius + ".png";
        int extent = layout.extent();
        int width = extent * 2 + 1;
        var image = new BufferedImage(width, width, BufferedImage.TYPE_INT_ARGB);
        for (int row = 0; row < width; row++) {
            int z = layout.z() + row - extent;
            for (int col = 0; col < width; col++) {
                int x = layout.x() + col - extent;
                if (!layout.touches(x, z)) continue;
                int shade = Math.clamp(layout.blendedGround(x, z) - 64, -28, 36);
                int colour;
                if (layout.paving(x, z) != 0) {
                    var street = layout.street(x, z);
                    colour = street == null ? 0xbba994 : switch (street) {
                        case ARTERIAL -> 0x4d4035;
                        case COLLECTOR -> 0x7e6350;
                        case LOCAL -> 0x9d8872;
                    };
                } else if (layout.water(x, z) != CityLayout.DRY) {
                    colour = 0x508eab;
                } else {
                    int base = layout.district(x, z) == dev.moderncities.plan.CityPlan.District.PARK ? 0x63865c : 0xa5b28e;
                    colour = base + shade * 0x010101;
                }
                image.setRGB(col, row, colour | 0xff000000);
            }
        }
        ImageIO.write(image, "png", Path.of(filename).toFile());
        result.writeInputs(Path.of(filename.replace(".png", "-inputs.json")));
        result.writeGraph(Path.of(filename.replace(".png", "-graph.json")));
        record(report, String.format(Locale.ROOT, "%s | site (%d, %d) | final radius %d | %d streets | %d bridges | %s",
                filename, layout.x(), layout.z(), layout.radius(), result.streets(), result.bridges(), result.timings().summary()));
        record(report, "Layout SHA-256 " + layout.sha256());
        return true;
    }

    private static void record(StringBuilder report, String message) {
        LOGGER.info(message);
        report.append(message).append('\n');
    }
}
