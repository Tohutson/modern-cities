package dev.moderncities.verify;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

/** Captures fixed camera positions from a development copy of a generated world. */
public final class CityScreenshots implements ClientModInitializer {
    private static final int SETTLE_TICKS = 180;
    private List<View> views;
    private int index;
    private int ticks;
    private volatile boolean saved;
    private ArmorStand stand;

    private record View(String name, double x, double y, double z, float yaw, float pitch, Vec3 scale) {
        private static View parse(String line) {
            String[] fields = line.strip().split("\\s+");
            if ((fields.length != 6 && fields.length != 9) || !fields[0].matches("[a-z0-9-]+")) {
                throw new IllegalArgumentException("Expected camera name x y z yaw pitch, with optional scale figure x y z");
            }
            Vec3 scale = fields.length == 9
                    ? new Vec3(Double.parseDouble(fields[6]), Double.parseDouble(fields[7]), Double.parseDouble(fields[8]))
                    : null;
            return new View(fields[0], Double.parseDouble(fields[1]), Double.parseDouble(fields[2]),
                    Double.parseDouble(fields[3]), Float.parseFloat(fields[4]), Float.parseFloat(fields[5]), scale);
        }
    }

    @Override
    public void onInitializeClient() {
        String filename = System.getProperty("moderncities.verify.cameras");
        if (filename == null) {
            return;
        }
        try {
            views = Files.readAllLines(Path.of(filename)).stream().filter(line -> !line.isBlank())
                    .map(View::parse).toList();
            if (views.isEmpty()) {
                throw new IllegalArgumentException("At least one camera is required");
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft client) {
        client.options.pauseOnLostFocus = false;
        var server = client.getSingleplayerServer();
        if (server == null || client.player == null || client.gui.screen() != null) {
            return;
        }
        if (index == views.size()) {
            client.stop();
            return;
        }
        View view = views.get(index);
        if (ticks == 0) {
            if (index == 0) {
                client.gui.hud.toggle();
                client.options.setCameraType(CameraType.FIRST_PERSON);
                client.options.fov().set(70);
                client.options.fovEffectScale().set(0.0);
                client.options.bobView().set(false);
            }
            var id = client.player.getUUID();
            server.execute(() -> {
                var player = server.getPlayerList().getPlayer(id);
                if (player != null) {
                    if (stand != null) {
                        stand.discard();
                        stand = null;
                    }
                    var level = server.overworld();
                    player.setGameMode(view.scale() == null ? GameType.SPECTATOR : GameType.ADVENTURE);
                    player.teleportTo(level, view.x(), view.y(), view.z(), Set.of(),
                            view.yaw(), view.pitch(), false);
                    if (view.scale() != null) {
                        Vec3 scale = view.scale();
                        level.getChunkAt(BlockPos.containing(scale));
                        stand = new ArmorStand(level, scale.x(), scale.y(), scale.z());
                        level.addFreshEntity(stand);
                    }
                }
            });
        }
        ticks++;
        if (ticks == SETTLE_TICKS) {
            saved = false;
            Screenshot.grab(client.gameDirectory, view.name() + ".png", client.gameRenderer.mainRenderTarget(), 1,
                    message -> saved = true);
        } else if (ticks > SETTLE_TICKS && saved) {
            if (!client.gameDirectory.toPath().resolve("screenshots").resolve(view.name() + ".png").toFile().isFile()) {
                throw new IllegalStateException("Could not capture camera " + view.name());
            }
            index++;
            ticks = 0;
        }
    }
}
