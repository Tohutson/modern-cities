package dev.moderncities.plan;

import java.util.List;

import dev.moderncities.plan.SiteSelector.Site;

/** The plan in world coordinates. Rendering and future construction consume this same geometry. */
public record CityPlan(long seed, Site site, Relief relief, Water water, List<Street> streets, List<Block> blocks) {
    public CityPlan {
        streets = List.copyOf(streets);
        blocks = List.copyOf(blocks);
    }

    public record Point(double x, double z) {
        public Point toward(Point other, double fraction) {
            return new Point(x + (other.x - x) * fraction, z + (other.z - z) * fraction);
        }

        public double distance(Point other) {
            return Math.hypot(other.x - x, other.z - z);
        }
    }

    public record Water(List<Point> river, double riverWidth, List<Point> lake, boolean joinsVanilla) {
        public Water {
            river = List.copyOf(river);
            lake = List.copyOf(lake);
        }

        public boolean covers(Point point) {
            if (insideLake(point)) {
                return true;
            }
            for (int index = 1; index < river.size(); index++) {
                Point start = river.get(index - 1);
                Point end = river.get(index);
                double dx = end.x - start.x;
                double dz = end.z - start.z;
                double projection = ((point.x - start.x) * dx + (point.z - start.z) * dz) / (dx * dx + dz * dz);
                Point closest = start.toward(end, Math.clamp(projection, 0, 1));
                if (point.distance(closest) <= riverWidth / 2) {
                    return true;
                }
            }
            return false;
        }

        private boolean insideLake(Point point) {
            boolean inside = false;
            Point previous = lake.getLast();
            for (Point next : lake) {
                if ((previous.z > point.z) != (next.z > point.z)) {
                    double crossing = previous.x + (next.x - previous.x)
                            * (point.z - previous.z) / (next.z - previous.z);
                    if (point.x < crossing) {
                        inside = !inside;
                    }
                }
                previous = next;
            }
            return inside;
        }
    }

    public enum StreetClass {
        LOCAL(5, 24), COLLECTOR(8, 46), ARTERIAL(13, 68);

        private final int width;
        private final int maxBridgeSpan;

        StreetClass(int width, int maxBridgeSpan) {
            this.width = width;
            this.maxBridgeSpan = maxBridgeSpan;
        }

        public int width() {
            return width;
        }

        public int maxBridgeSpan() {
            return maxBridgeSpan;
        }
    }

    public record Bridge(double start, double end) {}

    public record Street(Point start, Point end, StreetClass streetClass, List<Bridge> bridges) {
        public Street {
            bridges = List.copyOf(bridges);
        }
    }

    public enum District { RESIDENTIAL, COMMERCIAL, CENTRE, PARK }

    public record Block(List<Point> boundary, District district) {
        public Block {
            boundary = List.copyOf(boundary);
        }
    }
}
