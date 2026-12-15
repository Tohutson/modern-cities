"""Build an isolated review overlay from already-built Loom development classes."""
from pathlib import Path
import os
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[2]
EVIDENCE = ROOT / "evidence/task8"
CLASSES = ROOT / "build/classes/java/main"
JAVA = ROOT / "src/main/java/dev/moderncities"
ARGUMENTS = ROOT / "build/loom-cache/argFiles"
OVERLAY = EVIDENCE / "classes"


def replace(source, old, new):
    if source.count(old) != 1:
        raise ValueError(f"Expected a single review insertion point for {old!r}")
    return source.replace(old, new)


def write_capture_source(sources):
    capture = (JAVA / "verify/CityScreenshots.java").read_text()
    capture = replace(capture, "import net.minecraft.client.Minecraft;",
                      """import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;""")
    capture = replace(capture, "SETTLE_TICKS = 180", "SETTLE_TICKS = 360")
    capture = replace(capture, "float yaw, float pitch) {", "float yaw, float pitch, BlockPos marker) {")
    capture = replace(capture, "fields.length != 6", "(fields.length != 6 && fields.length != 9)")
    capture = replace(capture, "Float.parseFloat(fields[4]), Float.parseFloat(fields[5]));",
                      """Float.parseFloat(fields[4]), Float.parseFloat(fields[5]),
                    fields.length == 9 ? new BlockPos(Integer.parseInt(fields[6]), Integer.parseInt(fields[7]),
                            Integer.parseInt(fields[8])) : null);""")
    capture = replace(capture, "                    player.setGameMode(GameType.SPECTATOR);",
                      """                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),
                            "time set noon");
                    if (view.marker() != null) {
                        server.overworld().setBlockAndUpdate(view.marker(), Blocks.GOLD_BLOCK.defaultBlockState());
                        server.overworld().setBlockAndUpdate(view.marker().above(), Blocks.GOLD_BLOCK.defaultBlockState());
                    }
                    player.setGameMode(GameType.SPECTATOR);""")
    (sources / "CityScreenshots.java").write_text(capture)


def main():
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    sources = EVIDENCE / "overlay-source"
    sources.mkdir(exist_ok=True)
    shutil.copytree(CLASSES, OVERLAY, dirs_exist_ok=True)

    planner = replace((JAVA / "plan/CityPlanner.java").read_text(),
                      "MAX_LAYOUT_RADIUS = 640", "MAX_LAYOUT_RADIUS = 2000")
    (sources / "CityPlanner.java").write_text(planner)
    # Recompile the save reader because javac inlines the radius constant.
    shutil.copyfile(JAVA / "plan/CityLayout.java", sources / "CityLayout.java")

    audit = replace(
        (JAVA / "world/CityWorldAudit.java").read_text(),
        "        }\n        generationNanos = System.nanoTime() - started;",
        """            if ((offset / chunkBatch) % 8 == 0 || offset + batch.size() == requested) {
                System.out.printf("Scale audit generated %d of %d chunks in %.3fs%n",
                        offset + batch.size(), requested, (System.nanoTime() - started) / 1e9);
            }
        }
        generationNanos = System.nanoTime() - started;""",
    )
    (sources / "CityWorldAudit.java").write_text(audit)

    preview = (JAVA / "preview/CityPreview.java").read_text()
    preview = replace(preview, "            Terrain terrain = vanilla.atSpawnTarget();\n", "")
    preview = replace(
        preview,
        "                complete &= render(seed, terrain, vanilla, radius, minLand, report);",
        """                VanillaTerrain radiusTerrain = new VanillaTerrain(server.overworld());
                try {
                    complete &= render(seed, radiusTerrain.atSpawnTarget(), radiusTerrain, radius, minLand, report);
                } catch (RuntimeException exception) {
                    record(report, "Radius " + radius + " failed: " + exception);
                    LOGGER.error("Scale sample failed", exception);
                    complete = false;
                }
                Files.writeString(Path.of("preview-report.txt"), report);""",
    )
    preview = replace(preview, "            VanillaTerrain vanilla = new VanillaTerrain(server.overworld());\n", "")
    preview = replace(
        preview, "        if (result.plan() == null) {",
        """        ScaleEvidence.write(seed, radius, result, System.nanoTime() - start);
        if (result.plan() == null) {""",
    )
    (sources / "CityPreview.java").write_text(preview)
    shutil.copyfile(Path(__file__).with_name("ScaleEvidence.java"), sources / "ScaleEvidence.java")

    write_capture_source(sources)

    classpath = (ARGUMENTS / "runCityWorld").read_text().splitlines()[1].strip('"')
    java_home = os.environ.get("JAVA_HOME")
    javac = str(Path(java_home) / "bin/javac") if java_home else "javac"
    subprocess.run([javac, "-proc:none", "-cp", classpath, "-d", str(OVERLAY),
                    *sorted(str(path) for path in sources.glob("*.java"))], check=True)
    for kind in ("CityWorld", "CityPreview", "CityScreenshots"):
        arguments = (ARGUMENTS / f"run{kind}").read_text()
        (EVIDENCE / f"{kind}.args").write_text(replace(arguments, str(CLASSES), str(OVERLAY)))


if __name__ == "__main__":
    main()
