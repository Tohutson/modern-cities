package dev.moderncities.bakeoff;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.LineSegment;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.quadtree.Quadtree;
import org.locationtech.jts.linearref.LengthIndexedLine;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

import static dev.moderncities.bakeoff.SketchNetwork.Road;
import static dev.moderncities.bakeoff.SketchNetwork.RoadClass.LOCAL;
import static dev.moderncities.bakeoff.SketchSite.GEOMETRY;

/** Checks whole growth proposals before adding them to the street network. */
final class StreetPlacement {
    private final SketchSite site;
    private final Quadtree index = new Quadtree();
    private final IdentityHashMap<Road, List<Coordinate>> junctions = new IdentityHashMap<>();
    private final org.locationtech.jts.geom.prep.PreparedGeometry centre;
    private final boolean projectedContacts;

    StreetPlacement(SketchSite site, List<Road> existing) {
        this(site, existing, false);
    }

    StreetPlacement(SketchSite site, List<Road> existing, boolean projectedContacts) {
        this.site = site;
        this.projectedContacts = projectedContacts;
        centre = PreparedGeometryFactory.prepare(SketchSite.intersection(site.safe,
                site.districts.get(SketchSite.DENSE).area().union(site.districts.get(SketchSite.RETAIL).area())));
        existing.forEach(this::record);
    }

    boolean place(List<Road> proposal, List<Road> result) {
        if (!admit(proposal)) return false;
        result.addAll(proposal);
        return true;
    }

    boolean admit(List<Road> proposal) {
        for (int i = 0; i < proposal.size(); i++) {
            Road road = proposal.get(i);
            if (!road.path().isSimple() || !site.prepared.covers(road.path())) return false;
            List<Road> neighbors = nearby(road, site.m(80));
            neighbors.addAll(proposal.subList(0, i));
            if (!fits(road, neighbors)) return false;
        }
        proposal.forEach(this::record);
        return true;
    }

    private boolean fits(Road road, List<Road> neighbors) {
        var crossings = new ArrayList<Coordinate>();
        for (Road other : neighbors) {
            if (!other.bridge() && (parallel(road.path(), other.path())
                    || parallel(other.path(), road.path()))) return false;
            var meeting = meetings(road.path(), other.path());
            if (meeting == null) return false;
            for (Coordinate at : meeting) {
                if (other.type() != LOCAL && tooClose(other.path(), at, junctions.getOrDefault(other, List.of())))
                    return false;
                if (road.type() != LOCAL && tooClose(road.path(), at, crossings)) return false;
                crossings.add(at);
            }
        }
        return true;
    }

    private boolean tooClose(LineString path, Coordinate at, List<Coordinate> existing) {
        var along = new LengthIndexedLine(path);
        double station = along.project(at);
        for (Coordinate there : existing) {
            if (at.distance(there) >= site.m(60) || at.distance(there) < site.m(.005)) continue;
            if (Math.abs(along.project(there) - station) < site.m(60)) return true;
        }
        return false;
    }

    private boolean parallel(LineString path, LineString other) {
        var first = path.getCoordinates();
        var second = other.getCoordinates();
        double overlap = 0;
        for (int i = 1; i < first.length; i++) {
            var a = new LineSegment(first[i - 1], first[i]);
            if (a.getLength() == 0) continue;
            double endOfOverlap = 0;
            var matches = new ArrayList<double[]>();
            for (int j = 1; j < second.length; j++) {
                var b = new LineSegment(second[j - 1], second[j]);
                if (b.getLength() == 0 || Math.abs(Math.IEEEremainder(a.angle() - b.angle(), Math.PI))
                        > Math.toRadians(12)) continue;
                double p = a.projectionFactor(b.p0), q = a.projectionFactor(b.p1);
                double start = Math.max(0, Math.min(p, q)), end = Math.min(1, Math.max(p, q));
                if (end <= start) continue;
                Coordinate middle = a.pointAlong((start + end) / 2);
                double separation = site.m(centre.covers(GEOMETRY.createPoint(middle)) ? 60
                        : site.postwar(middle) ? 80 : 70);
                if (b.distance(middle) < separation) matches.add(new double[]{start, end});
            }
            matches.sort(java.util.Comparator.comparingDouble(pair -> pair[0]));
            for (double[] match : matches) {
                if ((match[0] - endOfOverlap) * a.getLength() > site.m(2)) overlap = 0;
                overlap += Math.max(0, match[1] - Math.max(match[0], endOfOverlap)) * a.getLength();
                if (overlap >= site.m(45)) return true;
                endOfOverlap = Math.max(endOfOverlap, match[1]);
            }
            if ((1 - endOfOverlap) * a.getLength() > site.m(2)) overlap = 0;
        }
        return false;
    }

    private List<Road> nearby(Road road, double distance) {
        var envelope = new Envelope(road.path().getEnvelopeInternal());
        envelope.expandBy(distance);
        var result = new ArrayList<Road>();
        index.query(envelope, item -> {
            var other = (Road) item;
            if (other.path().getEnvelopeInternal().intersects(envelope)) result.add(other);
        });
        return result;
    }

    void record(Road road) {
        var meets = new ArrayList<Coordinate>();
        for (Road other : nearby(road, projectedContacts ? .002 : 0)) {
            var contacts = meetings(road.path(), other.path());
            if (contacts == null) contacts = SketchSite.intersection(road.path(), other.path()).getCoordinates();
            for (Coordinate at : contacts) {
                meets.add(at);
                junctions.get(other).add(at);
            }
        }
        junctions.put(road, meets);
        index.insert(road.path().getEnvelopeInternal(), road);
    }

    private Coordinate[] meetings(LineString a, LineString b) {
        if (projectedContacts) return projectedMeetings(a, b);
        if (!a.getEnvelopeInternal().intersects(b.getEnvelopeInternal())) return new Coordinate[0];
        var meeting = SketchSite.intersection(a, b);
        return meeting.isEmpty() || meeting.getDimension() == 0 ? meeting.getCoordinates() : null;
    }

    static Coordinate[] projectedMeetings(LineString a, LineString b) {
        var near = new Envelope(a.getEnvelopeInternal());
        near.expandBy(.002);
        if (!near.intersects(b.getEnvelopeInternal())) return new Coordinate[0];
        var meeting = SketchSite.intersection(a, b);
        if (!meeting.isEmpty() && meeting.getDimension() != 0) return null;
        var at = new ArrayList<>(List.of(meeting.getCoordinates()));
        addProjectedEnds(a, b, at);
        addProjectedEnds(b, a, at);
        return at.toArray(Coordinate[]::new);
    }

    private static void addProjectedEnds(LineString a, LineString b, List<Coordinate> at) {
        var index = new LengthIndexedLine(b);
        for (Coordinate end : new Coordinate[]{a.getCoordinateN(0), a.getCoordinateN(a.getNumPoints() - 1)}) {
            var p = index.extractPoint(index.project(end));
            if (p.distance(end) < .001 && at.stream().noneMatch(other -> other.distance(p) < .002)) at.add(p);
        }
    }
}
