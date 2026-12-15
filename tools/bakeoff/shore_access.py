"""Consolidate preview shorelines and leave roadless islands as natural land."""
import argparse
from collections import Counter
import json

import numpy as np
from pathlib import Path
from time import perf_counter

import shapely as geo
from shapely.geometry import LineString, Point, Polygon, box, mapping, shape

from waterworks import building_square, fill_reached, polygons, rim_water, road, separate_reach

# Preserve the approaches and the exact vanilla seam when reshaping the shore.
BRIDGE_SETBACK = 32
RIM_SETBACK = 36
ISLET_MAX_AREA = 600
ISLET_MAX_WIDTH = 18
MIN_BRIDGE_SPACING = 500


def bridge_corridors(site):
    spans = []
    for bridge in site["bridge_sites"]:
        span = LineString(bridge["span"])
        midpoint = span.interpolate(.5, normalized=True)
        if bridge["road_class"] not in ("arterial", "collector") or bridge["min_bank_angle_deg"] < 70:
            raise ValueError(f'{bridge["id"]} lacks the class or crossing angle for a main-road bridge')
        if any(midpoint.distance(other.interpolate(.5, normalized=True)) < MIN_BRIDGE_SPACING
               for other in spans):
            raise ValueError(f'{bridge["id"]} is within {MIN_BRIDGE_SPACING} m of another crossing')
        spans.append(span)
    return geo.union_all(geo.buffer(spans, BRIDGE_SETBACK, quad_segs=3))


def plan_water(site, raw, rim, roads):
    footprint = shape(site["land"]).union(shape(site["water"]))
    previous, corrections = rim_water(shape(site["water"]), footprint, site["radius"], rim)
    previous, upper, weir = separate_reach(previous, site["seed"])
    step = raw["sampleStep"]
    runs = [(r["x"], r["z"], r["count"]) for r in raw["vanillaWater"]]
    starts, rows, counts = np.asarray(runs).T
    native = geo.union_all(geo.box(starts-step/2, rows-step/2,
                                   starts + step*(counts-.5), rows+step/2))
    native, _ = rim_water(native, footprint, site["radius"], rim)
    inner = footprint.buffer(-RIM_SETBACK, quad_segs=2)
    seam = footprint.difference(inner)
    bridges = bridge_corridors(site)
    river = shape(site["river_centreline"])
    x, z = site["world_origin_xz"]
    lake = Polygon([(p["x"] - x, p["z"] - z) for p in raw["water"]["lake"]])
    # Keep the continuous river spine and the planned lake's basin. Pull back
    # redundant outer shelves outside the protected approaches and seam.
    core = river.buffer(site["river_width"] * .32, quad_segs=4).union(lake.buffer(-24, quad_segs=4))
    held_water = geo.union_all([native, core, bridges, seam, upper.buffer(4), weir.buffer(4)])
    cutback = previous.difference(held_water)
    water = previous.difference(cutback)
    dry = footprint.difference(water)
    park = geo.union_all([shape(p) for p in site["parks"]]).intersection(dry)
    road_tree = geo.STRtree(roads)
    # Absorb tiny islets into the same basin. Keep the original park, the dry
    # weir/shoulder, and any bank with an existing street or bridge approach.
    protected = geo.union_all([seam, bridges, upper.buffer(4), weir.buffer(4), park])
    geo.prepare(protected)
    submerged = [p for p in polygons(dry)
                 if p.area <= ISLET_MAX_AREA and 2*p.area/p.length < ISLET_MAX_WIDTH
                 and not protected.intersects(p)
                 and not len(road_tree.query(p, predicate="dwithin", distance=2))]
    absorbed = geo.union_all(submerged)
    water = water.union(absorbed)
    return water, previous, native, upper, weir, park, footprint, corrections, absorbed, cutback


def routes(land, park, roads):
    eligible = sorted(polygons(land.difference(park)), key=lambda p: (-p.area, p.bounds))
    tree = geo.STRtree(roads)
    reached, natural, additions = [], [], []
    for tract in eligible:
        geo.prepare(tract)
        streets = [roads[i] for i in sorted(tree.query(tract, predicate="intersects"))
                   if tract.covers(roads[i]) or tract.intersection(roads[i]).length > .2]
        if streets:
            reached.append(tract)
            if tract.area > 3_000:
                additions.extend(road(path) for path in fill_reached(tract, streets, pitch=22))
        else:
            natural.append(tract)
    return reached, natural, additions


def provenance(previous, native, park, footprint, site, roads, old_access):
    """Counterfactual origins for the exact parcels enumerated in the prior audit."""
    old_dry = footprint.difference(previous).difference(park)
    native_dry = list(polygons(footprint.difference(native).difference(park)))
    dry_tree = geo.STRtree(native_dry)
    tree = geo.STRtree(roads)
    baseline = set()
    for i, p in enumerate(native_dry):
        if any(p.intersection(roads[j]).length > .2 for j in tree.query(p, predicate="intersects")):
            baseline.add(i)
    result = {}
    for category in ("newLand", "unserved", "slivers"):
        counts = Counter()
        for parcel in old_access[category]:
            point = Point(parcel["x"], parcel["z"])
            candidates = dry_tree.query(point, predicate="covered_by")
            if not len(candidates):
                cause = "shore or exact rim overlay"
            elif any(i in baseline for i in candidates):
                cause = "planned river or lake"
            else:
                cause = "native water"
            counts[cause] += 1
        result[category] = dict(counts)
    # The earlier inventory was based on unbuffered dry land. Count separately
    # any pocket created by the setback alone, on a land tract with C streets.
    dry_pieces = list(polygons(old_dry))
    reached = [p for p in dry_pieces if any(p.intersection(roads[i]).length > .2
               for i in tree.query(p, predicate="intersects"))]
    buffer = shape(site["buffer"]).buffer(1, quad_segs=3)
    counts = Counter()
    for p in polygons(geo.union_all(reached).difference(buffer)):
        if not any(p.intersection(roads[i]).length > .2 for i in tree.query(p, predicate="intersects")):
            counts["buildable" if building_square(p) is not None else "sub-block"] += 1
    result["bufferOnly"] = dict(counts)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("site", "raw", "graph", "rim", "previous", "output"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--plan-only", action="store_true")
    args = parser.parse_args()
    start = perf_counter()
    site = json.loads(args.site.read_text())
    raw = json.loads(args.raw.read_text())
    graph = json.loads(args.graph.read_text())
    roads = [LineString(e["coordinates"]) for e in graph["edges"] if not e.get("bridges")]
    water, previous, native, upper, weir, park, footprint, corrections, absorbed, cutback = (
        plan_water(site, raw, args.rim, roads))
    water_end = perf_counter()
    land = footprint.difference(water)
    reached, natural, additions = routes(land, park, roads)
    natural_union = geo.union_all(natural)
    payload = dict(water=mapping(water), upper=mapping(upper), weir=mapping(weir), upperLevel=68,
                   roads=additions, natural=mapping(natural_union), park=mapping(park),
                   boundaryMaskEdits=corrections)
    args.output.write_text(json.dumps(payload, separators=(",", ":")))
    end = perf_counter()
    print(f'{site["seed"]} shore and access {(end-start):.3f} s '
          f'(water {water_end-start:.3f}, access {end-water_end:.3f})', flush=True)
    if args.plan_only:
        return

    streets = roads + [LineString(row["coordinates"]) for row in additions]
    covered = geo.union_all(geo.buffer(streets, 100, quad_segs=8))
    eligible = geo.union_all(reached)
    checks = dict(
        original=provenance(previous, native, park, footprint, site, roads, json.loads(args.previous.read_text())),
        eligibleArea=eligible.area, coverage=covered.intersection(eligible).area / eligible.area,
        parkArea=park.area, naturalArea=natural_union.area, footprintArea=footprint.area,
        restoredArea=cutback.area, submergedArea=absorbed.area,
        nativeOutsidePlanArea=native.difference(water).area,
        phaseSeconds=dict(water=water_end-start, access=end-water_end, total=end-start),
        naturalPieces=[dict(x=p.representative_point().x, z=p.representative_point().y, area=p.area) for p in natural])
    audit = dict(checks=checks, restored=mapping(cutback), submerged=mapping(absorbed))
    args.output.with_suffix(".audit.json").write_text(json.dumps(audit, separators=(",", ":")))
    print(f'{site["seed"]}: {checks["coverage"]:.2%} coverage, {len(additions)} paths, '
          f'{len(natural)} natural pieces, {(end-start):.3f} s (water {water_end-start:.3f})')


if __name__ == "__main__":
    main()
