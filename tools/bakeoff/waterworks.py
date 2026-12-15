"""Prepare shoreline and access additions for the grown-history relief preview."""
import argparse
import gzip
import heapq
import itertools
import json
import math
from pathlib import Path
import struct
from time import perf_counter

import numpy as np
import shapely as geo
from shapely.geometry import GeometryCollection, LineString, Point, box, mapping, shape
from shapely.ops import nearest_points


def polygons(geometry):
    if geometry.geom_type == "Polygon":
        if not geometry.is_empty:
            yield geometry
    elif hasattr(geometry, "geoms"):
        for piece in geometry.geoms:
            yield from polygons(piece)


def rim_water(water, footprint, radius, path):
    """Join surveyed native columns on both sides of the radius without changing the survey."""
    raw = gzip.decompress(path.read_bytes())
    columns = np.frombuffer(raw, dtype=">i2", offset=struct.calcsize(">qiiii")).reshape(-1, 3)
    x, z, flags = columns.astype(np.int32).T
    inside = x*x + z*z <= radius*radius
    x, z, flags = x[inside], z[inside], flags[inside]
    wet = flags & 1 != 0
    before = geo.intersects_xy(water, x.astype(float), z.astype(float))
    added = x[wet & ~before], z[wet & ~before]
    removed = x[before & ~wet], z[before & ~wet]
    corrections = []
    for xs, zs in (added, removed):
        corrections.append(geo.union_all(geo.box(xs - .5, zs - .5, xs + .5, zs + .5)))
    result = water.difference(corrections[1]).union(corrections[0]).intersection(footprint)
    return result, [len(added[0]), len(removed[0])]


def separate_reach(water, seed):
    if seed != 4396:
        return water, GeometryCollection(), GeometryCollection()
    # The tributary's east arm shares water with other surveyed channels farther
    # upstream. Keep those contacts in the low basin with a dry shoulder.
    reach = next(piece for piece in polygons(water.intersection(box(930, -700, 1390, -175)))
                 if piece.covers(Point(940, -248)))
    shoulder = reach.buffer(2, quad_segs=2).difference(reach)
    weir = box(928, -277, 932, -219)
    upper = reach.difference(weir)
    revised = water.difference(shoulder.union(weir))
    return revised, upper, weir


def building_square(poly):
    """Find a complete one-block square centred on a world column."""
    if poly.area < 1:
        return None
    lo_x, lo_z, hi_x, hi_z = poly.bounds
    for z in range(math.ceil(lo_z + .5), math.floor(hi_z - .5) + 1):
        x = np.arange(math.ceil(lo_x + .5), math.floor(hi_x - .5) + 1)
        squares = geo.box(x - .5, z - .5, x + .5, z + .5)
        match = np.flatnonzero(geo.covers(poly, squares))
        if match.size:
            return Point(x[match[0]], z)
    return None


def line(a, b):
    return LineString([a, b])


def road(path, road_class="LOCAL", **properties):
    return dict(coordinates=list(path.coords), **{"class": road_class}, **properties)


def landing(poly, at, across, limit):
    vx, vz = at.x - across.x, at.y - across.y
    length = math.hypot(vx, vz)
    for depth in (limit, min(5, limit), min(2, limit), .6, .15):
        point = Point(at.x + vx * depth / length, at.y + vz * depth / length)
        if poly.contains(point) and poly.covers(line(at, point)):
            return point
    return None


def bank_angle(boundary, at, across):
    edge = min(geo.get_parts(boundary), key=lambda part: part.distance(at))
    along = edge.project(at)
    # Look locally so a snapped raster corner is not mistaken for a straight bank.
    a, b = edge.interpolate(max(0, along - 2)), edge.interpolate(along + 2)
    ux, uz = b.x - a.x, b.y - a.y
    vx, vz = across.x - at.x, across.y - at.y
    sine = abs(ux*vz - uz*vx) / max(1e-9, math.hypot(ux, uz)*math.hypot(vx, vz))
    return math.degrees(math.asin(min(1, sine)))


def crossing(first, second, water, main):
    choices = []
    maximum = 250 if main else 32
    a, b = nearest_points(first, second)
    candidates = [(a, b)]
    for source, target, swap in ((first, second, False), (second, first, True)):
        near = b if swap else a
        edge = min(geo.get_parts(source.boundary), key=lambda part: part.distance(near))
        at = edge.project(near)
        for offset in (-14, -8, -4, 4, 8, 14):
            point = edge.interpolate((at + offset) % edge.length)
            pair = (point, nearest_points(target, point)[0])
            candidates.append(pair[::-1] if swap else pair)
        for offset in (-24, -16, -12, -8, -4, -2, 0, 2, 4, 8, 12, 16, 24):
            point = edge.interpolate((at + offset) % edge.length)
            for dx, dz in ((1,0), (0,1), (-1,0), (0,-1)):
                ray = LineString([point, (point.x + maximum*dx, point.y + maximum*dz)])
                hit = ray.intersection(target)
                if not hit.is_empty:
                    pair = (point, nearest_points(hit, point)[0])
                    candidates.append(pair[::-1] if swap else pair)
    seen = set()
    for a, b in candidates:
        key = (round(a.x, 3), round(a.y, 3), round(b.x, 3), round(b.y, 3))
        if key in seen:
            continue
        seen.add(key)
        width = a.distance(b)
        if not (.75 <= width <= maximum):
            continue
        axis_run = line(a, b)
        test = line(axis_run.interpolate(.02), axis_run.interpolate(width - .02))
        if not water.covers(test):
            continue
        pa, pb = landing(first, a, b, 18 if main else 6), landing(second, b, a, 18 if main else 6)
        if pa is None or pb is None:
            continue
        angle = min(bank_angle(first.boundary, a, b), bank_angle(second.boundary, b, a))
        if angle < 69.5:
            continue
        axis = line(pa, pb)
        choices.append((width + (90-angle)*.12, axis, angle, width))
    return sorted(choices, key=lambda choice: choice[0])[:7]


def attach(poly, at, streets, corners):
    """Find a visible junction on the existing network or a previously added approach."""
    if not streets:
        return None
    ranked = [streets[i] for i in np.argsort(geo.distance(streets, at), kind="stable")[:32]]
    for street in ranked[:32]:
        foot = street.interpolate(street.project(at))
        if foot.distance(at) < .0001:
            return []
        if poly.covers(line(at, foot)):
            return [line(at, foot)]
        if street.geom_type != "LineString":
            continue
        for offset in (8, -8, 20, -20, 45, -45, 90, -90):
            near = street.interpolate(max(0, min(street.length, street.project(at) + offset)))
            if near.distance(at) > .0001 and poly.covers(line(at, near)):
                return [line(at, near)]
    # A dry bend along a concave bank can reach a street invisible from the landing.
    if poly not in corners:
        corners[poly] = geo.get_coordinates(poly.buffer(-.7, quad_segs=1))
    coordinates = corners[poly]
    square_distance = np.sum((coordinates - [at.x, at.y])**2, axis=1)
    for k in np.argsort(square_distance, kind="stable")[:18]:
        bend = Point(coordinates[k])
        if not poly.covers(line(at, bend)):
            continue
        for street in ranked[:16]:
            foot = street.interpolate(street.project(bend))
            if poly.covers(line(bend, foot)):
                return [path for path in (line(at, bend), line(bend, foot)) if path.length > .0001]
    return None


def fill_reached(poly, streets, pitch=20):
    """Grow streets into uncovered land along dry routes from the existing network."""
    geo.prepare(poly)
    lo_x, lo_z, hi_x, hi_z = poly.bounds
    xs = np.arange(math.ceil(lo_x / pitch)*pitch, hi_x, pitch)
    zs = np.arange(math.ceil(lo_z / pitch)*pitch, hi_z, pitch)
    if not len(xs) or not len(zs):
        return []
    gx, gz = np.meshgrid(xs, zs)
    xy = np.column_stack((gx.ravel(), gz.ravel()))
    points = geo.points(xy)
    dry = geo.contains(poly, points)
    ids = np.flatnonzero(dry)
    if not ids.size:
        return []
    width = len(xs)
    tree = geo.STRtree(streets)
    pairs, distances = tree.query_nearest(points[ids], return_distance=True, all_matches=False)
    road_distance = np.full(len(points), np.inf)
    road_distance[ids[pairs[0]]] = distances
    source = {}
    for position, road_id in zip(*pairs):
        node = ids[position]
        if road_distance[node] > 1.5*pitch:
            continue
        foot = streets[road_id].interpolate(streets[road_id].project(points[node]))
        if foot.distance(points[node]) < .0001 or poly.covers(line(points[node], foot)):
            source[node] = foot

    parent = np.full(len(points), -1, dtype=int)
    cost = np.full(len(points), np.inf)
    neighbours = [[] for _ in points]
    for dx, dz in ((1, 0), (0, 1), (1, 1), (-1, 1)):
        col, row = ids % width + dx, ids // width + dz
        valid = (col >= 0) & (col < width) & (row < len(zs))
        first = ids[valid]
        second = row[valid]*width + col[valid]
        valid = dry[second]
        first, second = first[valid], second[valid]
        segments = geo.linestrings(np.stack((xy[first], xy[second]), axis=1))
        valid = geo.covers(poly, segments)
        distance = math.hypot(dx, dz)*pitch
        for start, end in zip(first[valid], second[valid]):
            neighbours[start].append((end, distance))
            neighbours[end].append((start, distance))
    pending = [(road_distance[node], node) for node in source]
    for distance, node in pending:
        cost[node] = distance
    heapq.heapify(pending)
    while pending:
        distance, node = heapq.heappop(pending)
        if distance != cost[node]:
            continue
        for other, length in neighbours[node]:
            step = distance + length
            if step < cost[other]:
                cost[other], parent[other] = step, node
                heapq.heappush(pending, (step, other))

    additions, joins = [], set()
    # Cover the largest remaining gap first. Along a newly built branch, queued
    # routes stop at the exact point already added to the network.
    for _ in range(180):
        eligible = np.where(np.isfinite(cost) & (road_distance > 98), road_distance, -1)
        node = int(np.argmax(eligible))
        if eligible[node] < 0:
            break
        path = [xy[node]]
        end = node
        while parent[end] >= 0 and end not in joins:
            end = parent[end]
            path.append(xy[end])
        if end in source and end not in joins:
            point = source[end]
            if np.linalg.norm(path[-1] - [point.x, point.y]) > .0001:
                path.append(np.array([point.x, point.y]))
        if len(path) < 2:
            road_distance[node] = 0
            continue
        # Keep grid stations rather than skipping a station needed by a later
        # junction. Collinear points cost nothing in the rendered plan.
        branch = LineString(path)
        additions.append(branch)
        while node not in joins:
            joins.add(node)
            node = parent[node]
            if node < 0:
                break
        road_distance[ids] = np.minimum(road_distance[ids], geo.distance(points[ids], branch))
    return additions


def access(land, water, park, graph):
    pieces = sorted(polygons(land.difference(park)), key=lambda p: (-p.area, p.bounds))
    geo.prepare(pieces)
    tree = geo.STRtree(pieces)
    paths = [[] for _ in pieces]
    old = []
    for edge in graph["edges"]:
        path = LineString(edge["coordinates"])
        old.append(path)
        if not edge.get("bridges"):
            for index in tree.query(path, predicate="intersects"):
                if pieces[index].intersection(path).length > .2:
                    paths[index].append(path)
    reached = {index for index, streets in enumerate(paths) if streets}
    original = reached.copy()
    hold = {i for i, piece in enumerate(pieces) if i in reached or building_square(piece) is not None}
    possible = [[] for _ in pieces]
    nearby = tree.query(pieces, predicate="dwithin", distance=250)
    additions, bridge_axes, corners = [], [], {}
    for i in sorted(original):
        paths_added = fill_reached(pieces[i], paths[i])
        additions.extend(road(path) for path in paths_added)
        paths[i].extend(paths_added)
    geo.prepare(water)
    geo.prepare(park)
    for i, j in zip(*nearby):
        if i >= j or i not in hold or j not in hold or i in reached and j in reached:
            continue
        main = min(pieces[i].area, pieces[j].area) >= 8_000
        if not main and pieces[i].distance(pieces[j]) > 32:
            continue
        for score, axis, angle, width in crossing(pieces[i], pieces[j], water, main):
            if park.intersects(axis):
                continue
            if main:
                score -= 30
            possible[i].append((score, i, j, axis, angle, width, main))
            possible[j].append((score, j, i, LineString(list(axis.coords)[::-1]), angle, width, main))

    pending = []
    serial = itertools.count()
    for i in sorted(reached):
        for option in possible[i]:
            heapq.heappush(pending, (option[0], next(serial), option))
    while pending:
        _, _, (_, i, j, axis, angle, width, main) = heapq.heappop(pending)
        if j in reached or any(axis.crosses(other) for other in bridge_axes):
            continue
        start, end = Point(axis.coords[0]), Point(axis.coords[-1])
        approach = attach(pieces[i], start, paths[i], corners)
        if approach is None:
            continue
        kind = "COLLECTOR" if main else "LOCAL"
        bridge_axes.append(axis)
        additions.append(road(axis, kind, bridge=f"access-{len(bridge_axes):03d}", width=width, angle=angle))
        additions.extend(road(path, kind) for path in approach)
        paths[i].extend(approach + [axis])
        paths[j].append(axis)
        reached.add(j)
        for option in possible[j]:
            if option[2] not in reached:
                heapq.heappush(pending, (option[0], next(serial), option))

    # Route into pockets that the old network could not cover. This adds
    # branches to the graph without moving a founding street or an old bridge.
    for i in sorted(reached - original):
        if pieces[i].area < 2_000:
            continue
        paths_added = fill_reached(pieces[i], paths[i])
        additions.extend(road(path) for path in paths_added)
        paths[i].extend(paths_added)

    plan_end = perf_counter()
    all_streets = old + [LineString(entry["coordinates"]) for entry in additions]
    covered = geo.union_all(geo.buffer(all_streets, 100, quad_segs=8))
    def parcel(i):
        centre = pieces[i].representative_point()
        return dict(x=centre.x, z=centre.y, area=pieces[i].area, candidateCrossings=len(possible[i]))
    return additions, dict(
        reached=len(reached), originallyReached=len(original), newLand=[parcel(i) for i in sorted(reached-original)],
        unserved=[parcel(i) for i in sorted(hold-reached)], slivers=[parcel(i) for i in sorted(set(range(len(pieces)))-hold)],
        dryArea=land.area, coverage=covered.intersection(land).area / land.area,
        coverageOutsidePark=covered.intersection(land.difference(park)).area / land.difference(park).area,
    ), plan_end


def main():
    args = argparse.ArgumentParser(description=__doc__)
    for name in ("site", "graph", "rim", "output"):
        args.add_argument(name, type=Path)
    args = args.parse_args()
    start = perf_counter()
    raw = json.loads(args.site.read_text())
    water, land = shape(raw["water"]), shape(raw["land"])
    footprint = land.union(water)
    water, corrections = rim_water(water, footprint, raw["radius"], args.rim)
    water, upper, weir = separate_reach(water, raw["seed"])
    land = footprint.difference(water)
    park = geo.union_all([shape(feature) for feature in raw["parks"]])
    additions, checks, plan_end = access(land, water, park, json.loads(args.graph.read_text()))
    seconds = plan_end - start
    result = dict(water=mapping(water), upper=mapping(upper), weir=mapping(weir), upperLevel=68,
                  roads=additions, access=checks, boundaryMaskEdits=corrections)
    args.output.write_text(json.dumps(result, separators=(",", ":")))
    print(f"{raw['seed']}: {len(additions)} new paths, {checks['reached']} reached, "
          f"{len(checks['unserved'])} unserved, {len(checks['slivers'])} slivers; "
          f"{checks['coverage']:.2%} coverage; {seconds:.3f} s")


if __name__ == "__main__":
    main()
