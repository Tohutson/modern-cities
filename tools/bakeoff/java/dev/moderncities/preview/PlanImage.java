package dev.moderncities.preview;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import javax.imageio.ImageIO;

import dev.moderncities.plan.CityPlan;
import dev.moderncities.plan.CityLayout;
import dev.moderncities.plan.CityPlan.District;
import dev.moderncities.plan.CityPlan.StreetClass;
import dev.moderncities.plan.SiteSelector.Site;
import dev.moderncities.plan.Terrain;

final class PlanImage {
    private static final int MAP_X = 30;
    private static final int MAP_Y = 65;
    private static final int MAP_SIZE = 864;
    private static final int LEGEND_X = 932;
    private static final int IMAGE_WIDTH = 1236;
    private static final int IMAGE_HEIGHT = 976;

    private static final Color PAPER = color(0xf8f6ef);
    private static final Color INK = color(0x23352f);
    private static final Color MUTED = color(0x51655b);
    private static final Color RULE = color(0xd0d4c8);
    private static final Color VANILLA_WATER = color(0x7caab3);
    private static final Color OCEAN = color(0x6d9eac);
    private static final Color CITY_WATER = color(0x2f6f91);
    private static final Color CITY_EDGE = color(0x526358);
    private static final Color BLEND_EDGE = color(0x7c8976);
    private static final Color BRIDGE = color(0xf6cf7b);

    private final CityPlan plan;
    private final Terrain terrain;
    private final CityLayout layout;
    private final int extent;
    private final double scale;

    PlanImage(CityPlan plan, Terrain terrain, CityLayout layout) {
        this.plan = plan;
        this.terrain = terrain;
        this.layout = layout;
        Site site = plan.site();
        this.extent = site.radius() + site.blendWidth() + Math.max(64, site.radius() / 5);
        this.scale = MAP_SIZE / (2.0 * extent);
    }

    void write(Path path) throws IOException {
        BufferedImage image = new BufferedImage(IMAGE_WIDTH, IMAGE_HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setColor(PAPER);
            graphics.fillRect(0, 0, IMAGE_WIDTH, IMAGE_HEIGHT);
            map(graphics);
            legend(graphics);
        } finally {
            graphics.dispose();
        }
        if (!ImageIO.write(image, "png", path.toFile())) {
            throw new IOException("No PNG writer is available");
        }
    }

    private void map(Graphics2D graphics) {
        Graphics2D map = (Graphics2D) graphics.create(MAP_X, MAP_Y, MAP_SIZE, MAP_SIZE);
        try {
            terrain(map);
            drawBlendRing(map);
            drawGround(map);
            drawBoundaries(map);
            drawScale(map);
        } finally {
            map.dispose();
        }
        graphics.setStroke(new BasicStroke(1));
        graphics.setColor(RULE);
        graphics.drawRect(MAP_X, MAP_Y, MAP_SIZE, MAP_SIZE);
        text(graphics, "MODERN CITIES", MAP_X, 38, 20, INK, true);
        text(graphics, "MINECRAFT 26.2  /  OVERWORLD", MAP_X + 174, 38, 12, MUTED, true);
        text(graphics, "City and blend terrain shown at block resolution", MAP_X, 953, 13, MUTED, false);
    }

    private void terrain(Graphics2D graphics) {
        int step = Terrain.SAMPLE_STEP;
        Site site = plan.site();
        for (int dz = -extent / step * step - step; dz <= extent + step; dz += step) {
            for (int dx = -extent / step * step - step; dx <= extent + step; dx += step) {
                int worldX = site.x() + dx;
                int worldZ = site.z() + dz;
                Terrain.Column column = terrain.at(worldX, worldZ);
                if (column.water()) {
                    graphics.setColor(column.ocean() ? OCEAN : VANILLA_WATER);
                } else {
                    graphics.setColor(landColor(worldX, worldZ, column.height()));
                }
                int x1 = pixel(dx - step / 2.0);
                int z1 = pixel(dz - step / 2.0);
                int x2 = pixel(dx + step / 2.0);
                int z2 = pixel(dz + step / 2.0);
                graphics.fillRect(x1, z1, x2 - x1, z2 - z1);
            }
        }
    }

    private Color landColor(int x, int z, int height) {
        int east = terrain.at(x + Terrain.SAMPLE_STEP, z).height();
        int north = terrain.at(x, z - Terrain.SAMPLE_STEP).height();
        int shade = Math.clamp((east - north) * 2, -19, 19);
        double altitude = Math.clamp((height - 65) / 95.0, 0, 1);
        return new Color(197 + (int) (22 * altitude) + shade,
                207 - (int) (3 * altitude) + shade, 178 - (int) (11 * altitude) + shade);
    }

    private void drawBlendRing(Graphics2D graphics) {
        Site site = plan.site();
        Area ring = new Area(blendOutline());
        ring.subtract(new Area(circle(site.radius())));
        graphics.setColor(new Color(250, 240, 188, 63));
        graphics.fill(ring);
    }

    private void drawBoundaries(Graphics2D graphics) {
        Site site = plan.site();
        graphics.setColor(BLEND_EDGE);
        graphics.setStroke(dashed(1.4f, 3, 5));
        graphics.draw(blendOutline());
        graphics.setColor(CITY_EDGE);
        graphics.setStroke(dashed(1.7f, 8, 5));
        graphics.draw(circle(site.radius()));
    }

    private void drawGround(Graphics2D graphics) {
        int extent = layout.extent();
        int datum = layout.ground(layout.x(), layout.z());
        for (int dz = -extent; dz <= extent; dz++) {
            for (int dx = -extent; dx <= extent; dx++) {
                int x = layout.x() + dx;
                int z = layout.z() + dz;
                if (!layout.touches(x, z)) {
                    continue;
                }
                boolean wet = layout.water(x, z) != CityLayout.DRY;
                boolean city = layout.inside(x, z);
                int paving = layout.paving(x, z);
                int height = city ? layout.ground(x, z) : layout.blendedGround(x, z);
                Color color;
                if (layout.marking(x, z) == CityLayout.WHITE_PAINT) {
                    color = PAPER;
                } else if (layout.marking(x, z) == CityLayout.YELLOW_PAINT || layout.parapet(x, z)) {
                    color = BRIDGE;
                } else if (wet && paving != 0) {
                    color = BRIDGE;
                } else if (wet) {
                    color = layout.builtWater(x, z) ? CITY_WATER : VANILLA_WATER;
                } else if (paving == CityLayout.SIDEWALK) {
                    color = color(0xb6b6a6);
                } else if (paving != 0) {
                    color = streetColor(layout.street(x, z));
                } else if (city) {
                    color = districtColor(layout.district(x, z));
                } else {
                    color = color(0xd5d9b4);
                }
                if (!wet) {
                    int shade = Math.clamp((height - datum) * 2, -30, 32);
                    if (paving == 0 && contour(x, z, height)) {
                        shade -= 23;
                    }
                    color = shade(color, shade);
                }
                graphics.setColor(color);
                int left = pixel(dx - 0.5);
                int top = pixel(dz - 0.5);
                graphics.fillRect(left, top, pixel(dx + 0.5) - left, pixel(dz + 0.5) - top);
            }
        }
    }

    private boolean contour(int x, int z, int height) {
        if (Math.floorMod(height, 5) != 0) {
            return false;
        }
        return belowContour(x - 1, z, height) || belowContour(x, z - 1, height)
                || belowContour(x + 1, z, height) || belowContour(x, z + 1, height);
    }

    private boolean belowContour(int x, int z, int height) {
        if (!layout.touches(x, z) || layout.water(x, z) != CityLayout.DRY) {
            return false;
        }
        return (layout.inside(x, z) ? layout.ground(x, z) : layout.blendedGround(x, z)) < height;
    }

    private static Color shade(Color color, int shade) {
        return new Color(Math.clamp(color.getRed() + shade, 0, 255),
                Math.clamp(color.getGreen() + shade, 0, 255), Math.clamp(color.getBlue() + shade, 0, 255));
    }

    private void drawScale(Graphics2D graphics) {
        int blocks = plan.site().radius() < 300 ? 50 : 100;
        int width = (int) Math.round(blocks * scale);
        graphics.setColor(PAPER);
        graphics.fillRoundRect(16, MAP_SIZE - 61, width + 42, 43, 8, 8);
        int left = 33;
        int bottom = MAP_SIZE - 30;
        graphics.setStroke(new BasicStroke(2));
        graphics.setColor(INK);
        graphics.drawLine(left, bottom, left + width, bottom);
        graphics.drawLine(left, bottom - 4, left, bottom + 4);
        graphics.drawLine(left + width, bottom - 4, left + width, bottom + 4);
        text(graphics, blocks + " blocks", left, bottom - 8, 12, INK, true);

        graphics.setColor(PAPER);
        graphics.fillRoundRect(MAP_SIZE - 55, 17, 38, 54, 8, 8);
        int arrowX = MAP_SIZE - 36;
        text(graphics, "N", arrowX - 5, 34, 12, INK, true);
        graphics.setColor(INK);
        graphics.fillPolygon(new int[] {arrowX, arrowX - 7, arrowX, arrowX + 7},
                new int[] {41, 61, 56, 61}, 4);
    }

    private void legend(Graphics2D graphics) {
        Site site = plan.site();
        text(graphics, "City plan", LEGEND_X, 91, 32, INK, true);
        text(graphics, "Seed " + plan.seed(), LEGEND_X, 123, 16, INK, false);
        text(graphics, site.radius() + "-block radius", LEGEND_X, 148, 16, INK, false);
        text(graphics, String.format(Locale.ROOT, "Site  X %d  Z %d", site.x(), site.z()),
                LEGEND_X, 174, 15, MUTED, false);
        text(graphics, String.format(Locale.ROOT, "%.1f%% land  /  %d-block blend",
                site.landFraction() * 100, site.blendWidth()), LEGEND_X, 196, 15, MUTED, false);

        int y = section(graphics, "TERRAIN & WATER", 231);
        y = swatch(graphics, y, color(0xc5cfb2), "Vanilla land");
        y = swatch(graphics, y, VANILLA_WATER, "Vanilla water");
        y = swatch(graphics, y, CITY_WATER, "Planned river and lake");
        y = keyLine(graphics, y, MUTED, null, stroke(1), "5-block contour");
        y = keyLine(graphics, y, CITY_EDGE, null, dashed(1.7f, 8, 5), "City edge");
        y = keyLine(graphics, y, BLEND_EDGE, null, dashed(1.5f, 3, 5), "Blend ring");

        y = section(graphics, "STREETS", y + 12);
        for (StreetClass streetClass : List.of(StreetClass.ARTERIAL, StreetClass.COLLECTOR, StreetClass.LOCAL)) {
            String name = switch (streetClass) {
                case ARTERIAL -> "Arterial";
                case COLLECTOR -> "Collector";
                case LOCAL -> "Local street";
            };
            y = keyLine(graphics, y, streetCasing(streetClass), streetColor(streetClass),
                    stroke(3 + streetClass.ordinal() * 2), name);
        }
        y = keyLine(graphics, y, INK, BRIDGE, stroke(7), "Bridge");

        y = section(graphics, "BLOCK DISTRICTS", y + 12);
        y = swatch(graphics, y, districtColor(District.CENTRE), "Dense centre");
        y = swatch(graphics, y, districtColor(District.COMMERCIAL), "Commercial strip");
        y = swatch(graphics, y, districtColor(District.RESIDENTIAL), "Residential");
        y = swatch(graphics, y, districtColor(District.PARK), "Park");

        long bridges = plan.streets().stream().mapToLong(street -> street.bridges().size()).sum();
        y = section(graphics, "PLAN TOTALS", y + 12);
        text(graphics, plan.blocks().size() + " blocks  /  " + bridges + " bridges", LEGEND_X, y, 15, INK, false);
        String outlet = plan.water().joinsVanilla() ? "River joins vanilla water" : "River ends in a planned lake";
        text(graphics, outlet, LEGEND_X, y + 24, 15, MUTED, false);
    }

    private int section(Graphics2D graphics, String title, int y) {
        graphics.setColor(RULE);
        graphics.setStroke(stroke(1));
        graphics.drawLine(LEGEND_X, y, IMAGE_WIDTH - 30, y);
        text(graphics, title, LEGEND_X, y + 23, 12, MUTED, true);
        return y + 52;
    }

    private int swatch(Graphics2D graphics, int y, Color color, String label) {
        graphics.setColor(color);
        graphics.fillRoundRect(LEGEND_X, y - 13, 28, 15, 3, 3);
        graphics.setColor(RULE);
        graphics.setStroke(stroke(1));
        graphics.drawRoundRect(LEGEND_X, y - 13, 28, 15, 3, 3);
        text(graphics, label, LEGEND_X + 42, y, 14, INK, false);
        return y + 27;
    }

    private int keyLine(Graphics2D graphics, int y, Color outer, Color inner, BasicStroke stroke, String label) {
        graphics.setColor(outer);
        graphics.setStroke(stroke);
        graphics.drawLine(LEGEND_X + 2, y - 5, LEGEND_X + 26, y - 5);
        if (inner != null) {
            graphics.setColor(inner);
            graphics.setStroke(stroke(Math.max(1, stroke.getLineWidth() - 2)));
            graphics.drawLine(LEGEND_X + 2, y - 5, LEGEND_X + 26, y - 5);
        }
        text(graphics, label, LEGEND_X + 42, y, 14, INK, false);
        return y + 27;
    }

    private static void text(Graphics2D graphics, String text, int x, int y, int size, Color color, boolean bold) {
        graphics.setColor(color);
        graphics.setFont(new Font(Font.SANS_SERIF, bold ? Font.BOLD : Font.PLAIN, size));
        graphics.drawString(text, x, y);
    }

    private static Color streetCasing(StreetClass streetClass) {
        return switch (streetClass) {
            case ARTERIAL -> color(0x674b43);
            case COLLECTOR -> color(0x827364);
            case LOCAL -> color(0xa0a392);
        };
    }

    private static Color streetColor(StreetClass streetClass) {
        return switch (streetClass) {
            case ARTERIAL -> color(0xa8503b);
            case COLLECTOR -> color(0xdfb47f);
            case LOCAL -> color(0xfaf7e9);
        };
    }

    private static Color districtColor(District district) {
        return switch (district) {
            case CENTRE -> color(0xca9eab);
            case COMMERCIAL -> color(0xe6bfaa);
            case RESIDENTIAL -> color(0xe9dfc8);
            case PARK -> color(0x91ae85);
        };
    }

    private static Color color(int rgb) {
        return new Color(rgb);
    }

    private static BasicStroke stroke(double width) {
        return new BasicStroke((float) width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);
    }

    private static BasicStroke dashed(float width, float dash, float gap) {
        return new BasicStroke(width, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10, new float[] {dash, gap}, 0);
    }

    private int pixel(double offset) {
        return (int) Math.round(MAP_SIZE / 2.0 + offset * scale);
    }

    private Path2D blendOutline() {
        var path = new Path2D.Double();
        for (int index = 0; index < 256; index++) {
            double angle = index * Math.TAU / 256;
            double reach = layout.edgeRadius(angle);
            int x = pixel(reach * Math.cos(angle));
            int z = pixel(reach * Math.sin(angle));
            if (index == 0) {
                path.moveTo(x, z);
            } else {
                path.lineTo(x, z);
            }
        }
        path.closePath();
        return path;
    }

    private Ellipse2D circle(double radius) {
        double pixels = radius * scale;
        return new Ellipse2D.Double(MAP_SIZE / 2.0 - pixels, MAP_SIZE / 2.0 - pixels, pixels * 2, pixels * 2);
    }
}
