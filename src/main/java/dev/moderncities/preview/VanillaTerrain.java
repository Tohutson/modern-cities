package dev.moderncities.preview;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import com.mojang.datafixers.util.Pair;
import dev.moderncities.plan.Terrain;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

public final class VanillaTerrain implements Terrain.Source {
    private static final int CHUNK_WIDTH = 16;
    private static final int SAMPLES_PER_SIDE = CHUNK_WIDTH / Terrain.SAMPLE_STEP;

    private final NoiseBasedChunkGenerator generator;
    private final RandomState random;
    private final NoiseGeneratorSettings settings;
    private final NoiseSettings noise;
    private final Aquifer.FluidPicker fluids;
    private final Map<ChunkPos, Terrain.Column[]> chunks = new ConcurrentHashMap<>();
    private final Map<ChunkPos, Terrain.Column[]> exactChunks = new ConcurrentHashMap<>();
    private final BlockPos spawn;
    private final ClimateWater climateWater;

    public VanillaTerrain(ServerLevel level) {
        this((NoiseBasedChunkGenerator) level.getChunkSource().getGenerator(),
                level.getChunkSource().randomState(), level, level.registryAccess().lookupOrThrow(Registries.BIOME));
    }

    public VanillaTerrain(NoiseBasedChunkGenerator generator, RandomState random, LevelHeightAccessor heights,
            HolderGetter<Biome> biomes) {
        this.generator = generator;
        this.random = random;
        this.spawn = random.sampler().findSpawnPosition();
        this.settings = generator.generatorSettings().value();
        this.noise = settings.noiseSettings().clampToHeightAccessor(heights);
        this.fluids = overworldFluids(settings);
        this.climateWater = new ClimateWater(biomes);
    }

    public Terrain atSpawnTarget() {
        return new Terrain(spawn.getX(), spawn.getZ(), this);
    }

    /** A point estimate from vanilla's pre-aquifer surface and sea-level biome. */
    public Terrain.Column preliminary(int x, int z) {
        int height = (int) Math.floor(random.router().preliminarySurfaceLevel()
                .compute(new DensityFunction.SinglePointContext(x, 0, z)));
        var water = climateWater.at(random.sampler().sample(QuartPos.fromBlock(x),
                QuartPos.fromBlock(settings.seaLevel()), QuartPos.fromBlock(z)));
        return new Terrain.Column(height, water != WaterBiome.LAND, water == WaterBiome.OCEAN);
    }

    private enum WaterBiome { OCEAN, RIVER, LAND }

    /**
     * An equal-distance climate match in vanilla can favour the last leaf
     * visited by the calling worker. Select the nearest match per water class
     * and compare distances so scheduling cannot decide the classification.
     */
    private record ClimateWater(Climate.ParameterList<Climate.ParameterPoint> ocean,
            Climate.ParameterList<Climate.ParameterPoint> river, Climate.ParameterList<Climate.ParameterPoint> land) {
        ClimateWater(HolderGetter<Biome> biomes) {
            this(categories(biomes));
        }

        private ClimateWater(Map<WaterBiome, Climate.ParameterList<Climate.ParameterPoint>> categories) {
            this(categories.get(WaterBiome.OCEAN), categories.get(WaterBiome.RIVER), categories.get(WaterBiome.LAND));
        }

        private static Map<WaterBiome, Climate.ParameterList<Climate.ParameterPoint>> categories(HolderGetter<Biome> biomes) {
            var entries = new java.util.EnumMap<WaterBiome, ArrayList<Pair<Climate.ParameterPoint, Climate.ParameterPoint>>>(WaterBiome.class);
            for (var category : WaterBiome.values()) {
                entries.put(category, new ArrayList<>());
            }
            var preset = MultiNoiseBiomeSourceParameterList.knownPresets()
                    .get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
            for (var entry : preset.values()) {
                var biome = biomes.getOrThrow(entry.getSecond());
                var category = biome.is(BiomeTags.IS_OCEAN) ? WaterBiome.OCEAN
                        : biome.is(BiomeTags.IS_RIVER) ? WaterBiome.RIVER : WaterBiome.LAND;
                var point = entry.getFirst();
                entries.get(category).add(Pair.of(point, point));
            }
            var classes = new java.util.EnumMap<WaterBiome, Climate.ParameterList<Climate.ParameterPoint>>(WaterBiome.class);
            entries.forEach((category, points) -> classes.put(category, new Climate.ParameterList<>(points)));
            return classes;
        }

        WaterBiome at(Climate.TargetPoint target) {
            long sea = distance(ocean.findValue(target), target);
            long stream = distance(river.findValue(target), target);
            long dry = distance(land.findValue(target), target);
            if (sea <= stream && sea <= dry) {
                return WaterBiome.OCEAN;
            }
            return stream <= dry ? WaterBiome.RIVER : WaterBiome.LAND;
        }

        private static long distance(Climate.ParameterPoint point, Climate.TargetPoint target) {
            return square(point.temperature().distance(target.temperature()))
                    + square(point.humidity().distance(target.humidity()))
                    + square(point.continentalness().distance(target.continentalness()))
                    + square(point.erosion().distance(target.erosion()))
                    + square(point.depth().distance(target.depth()))
                    + square(point.weirdness().distance(target.weirdness()))
                    + square(point.offset());
        }

        private static long square(long value) {
            return value * value;
        }
    }

    @Override
    public Terrain.Column sample(int x, int z) {
        ChunkPos chunk = new ChunkPos(Math.floorDiv(x, CHUNK_WIDTH), Math.floorDiv(z, CHUNK_WIDTH));
        int column = Math.floorMod(x, CHUNK_WIDTH) / Terrain.SAMPLE_STEP;
        int row = Math.floorMod(z, CHUNK_WIDTH) / Terrain.SAMPLE_STEP;
        return chunks.computeIfAbsent(chunk, this::sampleChunk)[row * SAMPLES_PER_SIDE + column];
    }

    /** Survey the block-resolution disk, with each worker owning its interpolation caches. */
    public Terrain.Source exactDisk(int x, int z, int extent) {
        return exactAnnulus(x, z, 0, extent);
    }

    /** Survey only chunks touching the requested annulus. */
    public Terrain.Source exactAnnulus(int x, int z, int inner, int extent) {
        int minX = Math.floorDiv(x - extent, CHUNK_WIDTH);
        int minZ = Math.floorDiv(z - extent, CHUNK_WIDTH);
        int width = Math.floorDiv(x + extent, CHUNK_WIDTH) - minX + 1;
        int depth = Math.floorDiv(z + extent, CHUNK_WIDTH) - minZ + 1;
        var surveyed = new Terrain.Column[width * depth][];
        IntStream.range(0, surveyed.length).parallel().forEach(index -> {
            ChunkPos chunk = new ChunkPos(minX + index % width, minZ + index / width);
            int dx = x - Math.clamp(x, chunk.getMinBlockX(), chunk.getMaxBlockX());
            int dz = z - Math.clamp(z, chunk.getMinBlockZ(), chunk.getMaxBlockZ());
            int farX = Math.max(Math.abs(x - chunk.getMinBlockX()), Math.abs(x - chunk.getMaxBlockX()));
            int farZ = Math.max(Math.abs(z - chunk.getMinBlockZ()), Math.abs(z - chunk.getMaxBlockZ()));
            if (dx * dx + dz * dz < extent * extent && farX * farX + farZ * farZ >= inner * inner) {
                surveyed[index] = exactChunks.computeIfAbsent(chunk, key -> new SurfaceNoise(key).sample(key, 1, 0, 0));
            }
        });
        return (wx, wz) -> {
            int cx = Math.floorDiv(wx, CHUNK_WIDTH) - minX;
            int cz = Math.floorDiv(wz, CHUNK_WIDTH) - minZ;
            return surveyed[cz * width + cx][Math.floorMod(wz, CHUNK_WIDTH) * CHUNK_WIDTH
                    + Math.floorMod(wx, CHUNK_WIDTH)];
        };
    }

    private Terrain.Column[] sampleChunk(ChunkPos pos) {
        int step = Terrain.SAMPLE_STEP;
        int offsetX = Math.floorMod(spawn.getX(), step);
        int offsetZ = Math.floorMod(spawn.getZ(), step);
        return new SparseSurfaceNoise(pos, offsetX, offsetZ).sample(pos, step, offsetX, offsetZ);
    }

    // Match vanilla's global fluid picker for the Overworld noise settings.
    private static Aquifer.FluidPicker overworldFluids(NoiseGeneratorSettings settings) {
        Aquifer.FluidStatus air = new Aquifer.FluidStatus(DimensionType.MIN_Y * 2, Blocks.AIR.defaultBlockState());
        Aquifer.FluidStatus lava = new Aquifer.FluidStatus(-54, Blocks.LAVA.defaultBlockState());
        Aquifer.FluidStatus sea = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
        int lavaBelow = Math.min(-54, settings.seaLevel());
        return (x, y, z) -> SharedConstants.DEBUG_DISABLE_FLUID_GENERATION ? air : y < lavaBelow ? lava : sea;
    }

    // Reuse one vanilla interpolation setup per chunk. Stop each sampled column at its highest non-air block.
    private class SurfaceNoise extends NoiseChunk {
        SurfaceNoise(ChunkPos pos) {
            super(CHUNK_WIDTH / noise.getCellWidth(), random, pos.getMinBlockX(), pos.getMinBlockZ(),
                    noise, Beardifier.EMPTY, settings, fluids, Blender.empty());
        }

        Terrain.Column[] sample(ChunkPos pos, int step, int offsetX, int offsetZ) {
            int samplesPerSide = CHUNK_WIDTH / step;
            int width = cellWidth();
            Terrain.Column[] columns = new Terrain.Column[samplesPerSide * samplesPerSide];
            initializeForFirstCellX();
            for (int cellX = 0; cellX < CHUNK_WIDTH / width; cellX++) {
                advanceCellX(cellX);
                int firstX = firstSample(cellX * width, step, offsetX);
                int endX = (cellX + 1) * width;
                if (firstX < endX) {
                    for (int cellZ = 0; cellZ < CHUNK_WIDTH / width; cellZ++) {
                        int firstZ = firstSample(cellZ * width, step, offsetZ);
                        int endZ = (cellZ + 1) * width;
                        if (firstZ < endZ) {
                            surfaceCell(pos, step, firstX, endX, firstZ, endZ, cellZ, columns);
                        }
                    }
                }
                swapSlices();
            }
            stopInterpolation();
            return columns;
        }

        private int firstSample(int edge, int step, int offset) {
            return edge + Math.floorMod(offset - edge, step);
        }

        private void surfaceCell(ChunkPos pos, int step, int firstX, int endX, int firstZ, int endZ,
                int cellZ, Terrain.Column[] columns) {
            int height = cellHeight();
            int width = cellWidth();
            int side = CHUNK_WIDTH / step;
            int remaining = Math.ceilDiv(endX - firstX, step) * Math.ceilDiv(endZ - firstZ, step);
            for (int cellY = noise.height() / height - 1; cellY >= 0 && remaining > 0; cellY--) {
                selectCellYZ(cellY, cellZ);
                for (int stepY = height - 1; stepY >= 0 && remaining > 0; stepY--) {
                    int y = noise.minY() + cellY * height + stepY;
                    updateForY(y, (double) stepY / height);
                    for (int lx = firstX; lx < endX; lx += step) {
                        int x = pos.getBlockX(lx);
                        updateForX(x, (double) (lx % width) / width);
                        for (int lz = firstZ; lz < endZ; lz += step) {
                            int index = lz / step * side + lx / step;
                            if (columns[index] != null) {
                                continue;
                            }
                            int z = pos.getBlockZ(lz);
                            updateForZ(z, (double) (lz % width) / width);
                            BlockState state = getInterpolatedState();
                            if (state == null || !state.isAir()) {
                                columns[index] = column(x, y, z, state);
                                remaining--;
                            }
                        }
                    }
                }
            }
            for (int lx = firstX; lx < endX; lx += step) {
                for (int lz = firstZ; lz < endZ; lz += step) {
                    int index = lz / step * side + lx / step;
                    if (columns[index] == null) {
                        columns[index] = new Terrain.Column(noise.minY() - 1, false, false);
                    }
                }
            }
        }

        private Terrain.Column column(int x, int y, int z, BlockState state) {
            boolean water = state != null && state.getFluidState().is(FluidTags.WATER);
            boolean ocean = water && generator.getBiomeSource().getNoiseBiome(
                    QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z), random.sampler())
                    .is(BiomeTags.IS_OCEAN);
            return new Terrain.Column(y, water, ocean);
        }
    }

    private final class SparseSurfaceNoise extends SurfaceNoise {
        private final int columnIndex;

        SparseSurfaceNoise(ChunkPos pos, int offsetX, int offsetZ) {
            super(pos);
            int width = cellWidth();
            columnIndex = offsetX % width * width + offsetZ % width;
        }

        @Override
        public void fillAllDirectly(double[] values, DensityFunction function) {
            int plane = cellWidth() * cellWidth();
            if (cellWidth() > Terrain.SAMPLE_STEP || Terrain.SAMPLE_STEP % cellWidth() != 0
                    || values.length != plane * cellHeight()) {
                super.fillAllDirectly(values, function);
                return;
            }
            // The spawn lattice visits one X/Z position in each selected cell.
            // Let vanilla evaluate its original density function in cell-fill mode
            // at each of those Y positions, preserving interpolation order.
            for (int index = columnIndex; index < values.length; index += plane) {
                values[index] = function.compute(forIndex(index));
            }
        }
    }
}
