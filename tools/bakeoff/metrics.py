"""Compute comparable statistics from the shared graph and site formats."""
from collections import defaultdict
from dataclasses import dataclass
import cmath
import heapq
import math
from statistics import mean, median
import time

from shapely import STRtree, prepare, union_all
from shapely.geometry import LineString, Point, box
from shapely.ops import polygonize, substring

from model import CLASSES, parts

ANGLE_TOLERANCE = 3  # Degrees on the 90-degree lattice, including reflections.
GRAIN_CELL_METRES = 200
GRAIN_MAX_DELTA = 12
GRAIN_MIN_COHERENCE = 0.60
GRAIN_MIN_STREET_METRES = 90
CENTRALITY_ROOTS = 192
GRAIN_MIN_SHARE = 0.03
REACH_METRES = 200
COVERAGE_METRES = 100
COVERAGE_GOAL = 0.95
SPACING_MIN_COVERAGE = 0.5
THIN_BLOCK_METRES = 15
GRID_RUN_METRES = 180
GRID_SERVICE_METRES = 75
GRID_RUN_TURN_DEGREES = 15


def reached_area(parcel, streets, radius):
    """Buffer local batches before dissolving the full network coverage."""
    prepare(parcel)
    groups = defaultdict(list)
    for line in streets:
        dry = line if parcel.covers(line) else line.intersection(parcel)
        for piece in parts(dry, "LineString"):
            centre = piece.interpolate(0.5, normalized=True)
            groups[math.floor(centre.x/radius), math.floor(centre.y/radius)].append(piece)
    reached = [union_all(lines).buffer(radius) for lines in groups.values()]
    return parcel.intersection(union_all(reached))


def grid_continuity(graph, site, eligible):
    """Area near a straight street run through two or more real junctions."""
    headings = {}
    for i, edge in enumerate(graph.edges):
        chord = math.dist(graph.nodes[edge.start], graph.nodes[edge.end])
        if chord and not edge.bridges and edge.line.length <= chord * 1.035:
            headings[i] = line_bearing(edge.line)

    def heading_from(node, i):
        return headings[i] + (180 if graph.edges[i].end == node else 0)

    def extend(node, direction, used):
        length = junctions = 0
        while True:
            options = [(orient_delta(heading_from(node, i), direction, 360), i, other)
                       for other, i in graph.adj[node] if i in headings and i not in used]
            turn, i, other = min(options, default=(180, None, None))
            if turn > GRID_RUN_TURN_DEGREES:
                break
            junctions += len(graph.adj[node]) >= 3 and node not in graph.clipped
            length += graph.edges[i].line.length
            used.add(i)
            node = other
        return length, junctions

    qualifying = set()
    for i, heading in headings.items():
        edge = graph.edges[i]
        used = {i}
        forward, junctions = extend(edge.end, heading, used)
        backward, back_junctions = extend(edge.start, heading + 180, used)
        if junctions + back_junctions >= 2 and (forward + backward + edge.line.length) * site.scale >= GRID_RUN_METRES:
            qualifying.update(used)
    return reached_area(eligible, [graph.edges[i].line for i in sorted(qualifying)],
                        GRID_SERVICE_METRES / site.scale)


def avg(values):
    values = list(values)
    return mean(values) if values else None


def med(values):
    values = list(values)
    return median(values) if values else None


def ratio(n, d):
    return n / d if d else None


def bearing(a, b):
    return math.degrees(math.atan2(b[1] - a[1], b[0] - a[0])) % 360


def orient_delta(a, b, period=90):
    return abs(math.remainder(a - b, period))


def line_bearing(line):
    return bearing(line.coords[0], line.coords[-1])


def tangents(line):
    for a, b in zip(line.coords, list(line.coords)[1:]):
        length = math.dist(a, b)
        if length > 0:
            yield LineString([a, b]), bearing(a, b), length


def order(angles):
    bins = [0] * 36
    for angle in angles:
        bins[int(angle / 10) % 36] += 1
        bins[int((angle + 180) / 10) % 36] += 1
    n = sum(bins)
    if not n:
        return None, None
    h = -sum((x / n) * math.log(x / n) for x in bins if x)
    return h, 1 - ((h - 1.386) / (3.584 - 1.386)) ** 2


def gini(values):
    values = sorted(values)
    n = len(values)
    return ratio(sum((2*i - n + 1) * x for i, x in enumerate(values)), n * sum(values))


def edge_betweenness(graph):
    """Length-weighted Brandes, using a fixed spatially stratified set of roots."""
    nodes = sorted(graph.nodes, key=lambda node: (graph.nodes[node], graph.adj[node]))
    indices = {node: i for i, node in enumerate(nodes)}
    n = len(nodes)
    k = min(n, CENTRALITY_ROOTS)
    roots = [int((i + 0.5) * n / k) for i in range(k)]
    lengths = [e.line.length for e in graph.edges]
    neighbors = [[(indices[neighbor], index, lengths[index]) for neighbor, index in graph.adj[node]]
                 for node in nodes]
    centrality = [0.0] * len(lengths)
    for root in roots:
        dist = [math.inf] * n
        parents = [[] for _ in nodes]
        paths = [0] * n
        paths[root] = 1
        dist[root] = 0
        stack = []
        queue = [(0, root)]
        while queue:
            cost, here = heapq.heappop(queue)
            if cost != dist[here]:
                continue
            stack.append(here)
            for other, edge, length in neighbors[here]:
                candidate = cost + length
                if candidate < dist[other] - 1e-8:
                    dist[other] = candidate
                    parents[other] = [(here, edge)]
                    paths[other] = paths[here]
                    heapq.heappush(queue, (candidate, other))
                elif abs(candidate - dist[other]) <= 1e-8:
                    parents[other].append((here, edge))
                    paths[other] += paths[here]
        dependency = [0.0] * n
        for here in reversed(stack):
            factor = (1 + dependency[here]) / paths[here]
            for parent, edge in parents[here]:
                share = paths[parent] * factor
                dependency[parent] += share
                centrality[edge] += share
    return centrality, k


@dataclass
class Block:
    polygon: object
    short: float
    long: float
    centre: Point


def measure_blocks(graph, site):
    blocks = []
    for face in polygonize([e.line for e in graph.edges]):
        if face.area <= 0 or face.intersection(site.water).area > face.area * 0.05:
            continue
        fit = list(face.minimum_rotated_rectangle.exterior.coords)
        a, b = sorted((math.dist(fit[0], fit[1]), math.dist(fit[1], fit[2])))
        if a > 0:
            blocks.append(Block(face, a, b, face.representative_point()))
    return blocks


@dataclass
class Grain:
    polygon: object
    angle: float
    coherence: float
    street_length: float


def direction(moment):
    return (math.degrees(cmath.phase(moment)) / 4) % 90


def find_grains(graph, site):
    size = GRAIN_CELL_METRES / site.scale
    acc = defaultdict(lambda: [0j, 0.0])
    for edge in graph.edges:
        for segment, angle, _ in tangents(edge.line):
            x0, y0, x1, y1 = segment.bounds
            for ix in range(math.floor(x0 / size), math.floor(x1 / size) + 1):
                for iy in range(math.floor(y0 / size), math.floor(y1 / size) + 1):
                    tile = box(ix*size, iy*size, (ix+1)*size, (iy+1)*size)
                    length = segment.intersection(tile).length
                    acc[ix, iy][0] += cmath.rect(length, math.radians(4 * angle))
                    acc[ix, iy][1] += length

    ready = {cell for cell, (moment, length) in acc.items()
             if length * site.scale >= GRAIN_MIN_STREET_METRES
             and abs(moment) / length >= GRAIN_MIN_COHERENCE}
    grains = []
    tile_to_grain = {}
    for seed in sorted(ready, key=lambda cell: (-acc[cell][1], cell)):
        if seed not in ready:
            continue
        ready.remove(seed)
        moment, length = acc[seed]
        cells = [seed]
        for ix, iy in cells:
            for cell in ((ix-1, iy), (ix+1, iy), (ix, iy-1), (ix, iy+1)):
                if cell not in ready:
                    continue
                local, weight = acc[cell]
                if orient_delta(direction(local), direction(acc[seed][0])) <= GRAIN_MAX_DELTA:
                    ready.remove(cell)
                    cells.append(cell)
                    moment += local
                    length += weight
        geom = union_all([box(x*size, y*size, (x+1)*size, (y+1)*size) for x, y in cells])
        for cell in cells:
            tile_to_grain[cell] = len(grains)
        grains.append(Grain(geom.intersection(site.land), direction(moment), abs(moment) / length, length))

    contacts = defaultdict(list)
    for (x, y), a in tile_to_grain.items():
        for neighbor, boundary in (
            ((x+1, y), [(x+1, y), (x+1, y+1)]),
            ((x, y+1), [(x, y+1), (x+1, y+1)]),
        ):
            b = tile_to_grain.get(neighbor)
            if b is not None and a != b:
                line = LineString([(xx*size, yy*size) for xx, yy in boundary]).intersection(site.land)
                if line.length > 0:
                    contacts[min(a, b), max(a, b)].append(line)
    return grains, contacts


def corridor_centrelines(segments, scale):
    """Pair closely spaced, substantially overlapping carriageways for spacing only."""
    tree = STRtree([line for line, _, _ in segments])
    candidates = []
    for i, (line, angle, road) in enumerate(segments):
        if road == "local" or line.length * scale < 45:
            continue
        a, b = line.coords
        dx, dy = (b[0]-a[0])/line.length, (b[1]-a[1])/line.length
        for j in tree.query(line.buffer(40 / scale), predicate="intersects"):
            other, theta, other_class = segments[j]
            if j <= i or road != other_class or orient_delta(angle, theta, 180) > 6:
                continue
            along = sorted((x-a[0])*dx + (y-a[1])*dy for x,y in other.coords)
            lo, hi = max(0, along[0]), min(line.length, along[-1])
            if (hi-lo) * scale < 40 or hi-lo < 0.7 * min(line.length, other.length):
                continue
            samples = [line.interpolate(lo), line.interpolate(hi)]
            opposite = [other.interpolate(other.project(p)) for p in samples]
            gaps = [p.distance(q)*scale for p,q in zip(samples, opposite)]
            if min(gaps) < 5 or max(gaps) > 40:
                continue
            axis = LineString([((p.x+q.x)/2, (p.y+q.y)/2) for p,q in zip(samples, opposite)])
            candidates.append((-axis.length, sum(gaps), i, j, axis, road))
    occupied = defaultdict(list)
    result = []
    for _, _, i, j, axis, road in sorted(candidates, key=lambda row: row[:4]):
        intervals = []
        for index in (i,j):
            line = segments[index][0]
            lo, hi = sorted(line.project(Point(p)) for p in axis.coords)
            intervals.append((index, lo, hi))
        if any(any(min(hi,b)-max(lo,a) > 5/scale for a,b in occupied[index])
               for index,lo,hi in intervals):
            continue
        result.append((axis, line_bearing(axis), road))
        for index, lo, hi in intervals:
            occupied[index].append((lo,hi))
    for i, (line, angle, road) in enumerate(segments):
        start = 0
        for lo, hi in sorted(occupied[i]) + [(line.length, line.length)]:
            if (lo-start)*scale >= 12:
                result.append((substring(line, start, lo), angle, road))
            start = max(start, hi)
    return result


def spacing_samples(graph, site):
    """Probe normal to a street and keep the nearest approximately parallel street on either side."""
    segments = [(line, angle, edge.road) for edge in graph.edges
                for line, angle, _ in tangents(edge.line)]
    if site.is_reference:
        segments = corridor_centrelines(segments, site.scale)
    if not segments:
        return []
    tree = STRtree([line for line, _, _ in segments])
    result = []
    for index, (line, angle, road) in enumerate(segments):
        if line.length * site.scale < 12:
            continue
        centre = line.interpolate(0.5, normalized=True)
        x, y = centre.coords[0]
        dx, dy = math.cos(math.radians(angle + 90)), math.sin(math.radians(angle + 90))
        limit = (1800 if road == "arterial" else 250) / site.scale
        probe = LineString([(x-dx*limit, y-dy*limit), (x+dx*limit, y+dy*limit)])
        nearest = [math.inf, math.inf]
        main = [math.inf, math.inf]
        for j in tree.query(probe, predicate="intersects"):
            if j == index:
                continue
            other, other_angle, other_road = segments[j]
            if orient_delta(angle, other_angle, 180) > 15:
                continue
            for point in parts(probe.intersection(other), "Point"):
                delta = (point.x-x)*dx + (point.y-y)*dy
                distance = abs(delta)
                if distance * site.scale < 8:
                    continue
                side = int(delta > 0)
                nearest[side] = min(nearest[side], distance)
                if not site.is_reference and road == other_road == "arterial":
                    main[side] = min(main[side], distance)
        result.append((centre, [v * site.scale for v in nearest if math.isfinite(v)],
                       [v * site.scale for v in main if math.isfinite(v)]))
    return result


def tiger_arterial_spacing(graph, site):
    """Sample between distinct named surface arterials, using spacing-only centrelines."""
    spacing = []
    segments = []
    scale = site.scale
    for key, lines in graph.spacing_arterials.items():
        centred = corridor_centrelines([(part, angle, "arterial")
                                        for line in lines for part, angle, _ in tangents(line)], scale)
        segments.extend((line, angle, key) for line, angle, _ in centred)
    if not segments:
        return spacing
    tree = STRtree([line for line, _, _ in segments])
    for line, angle, key in segments:
        # Each probe represents metres of corridor, regardless of how TIGER cut it into records.
        count = max(1, math.ceil(line.length * scale / 50))
        nx, ny = math.cos(math.radians(angle + 90)), math.sin(math.radians(angle + 90))
        limit = 1800 / scale
        for i in range(count):
            centre = line.interpolate((i+.5)/count, normalized=True)
            x, y = centre.x, centre.y
            probe = LineString([(x-nx*limit, y-ny*limit), (x+nx*limit, y+ny*limit)])
            nearest = {}
            for j in tree.query(probe, predicate="intersects"):
                other, theta, name = segments[j]
                if name == key or orient_delta(angle, theta, 180) > 15:
                    continue
                for point in parts(probe.intersection(other), "Point"):
                    delta = (point.x-x)*nx + (point.y-y)*ny
                    side = delta > 0
                    gap = abs(delta) * scale
                    if gap < 8 or (side in nearest and gap >= nearest[side][1]):
                        continue
                    transect = LineString([centre, point])
                    if transect.intersection(site.water).length * scale > 1:
                        continue
                    nearest[side] = (transect, gap, name)
            spacing.extend((transect, gap, key, name, line.length*scale/count)
                           for transect, gap, name in nearest.values())
    return spacing


def weighted_median(values):
    ranked = sorted(values)
    midpoint = sum(weight for _, weight in ranked) / 2
    weight_seen = 0
    for value, weight in ranked:
        weight_seen += weight
        if weight_seen >= midpoint:
            return value


def water_errors(graph, site):
    errors = []
    wet_pieces = []
    for index, edge in enumerate(graph.edges):
        wet = edge.line.intersection(site.water)
        if wet.length == 0:
            continue
        bridge = union_all(edge.bridge_lines())
        # Buffer only for GEOS floating point roundoff in collinear pieces.
        missing = wet.difference(bridge.buffer(1e-6))
        if missing.length * site.scale > 0.5:
            errors.append((edge.line, list(parts(missing, "LineString"))))
        for piece in parts(wet.intersection(bridge.buffer(1e-6)), "LineString"):
            if piece.length * site.scale > 0.5:
                wet_pieces.append((piece, edge, index))

    # Count straight-through pieces on the same topological road as one deck.
    by_class = defaultdict(list)
    for piece, edge, index in wet_pieces:
        ends = []
        for end, inward in ((piece.coords[0], piece.coords[1]), (piece.coords[-1], piece.coords[-2])):
            point = Point(end)
            node = next((key for key in (edge.start, edge.end)
                         if point.distance(Point(graph.nodes[key])) < 1e-5), None)
            key = ("node", node) if node is not None else ("edge", index, tuple(round(v, 5) for v in end))
            ends.append((key, bearing(end, inward)))
        by_class[edge.road].append((piece, ends))
    spans = []
    for road, pieces in by_class.items():
        incident = defaultdict(list)
        for i, (_, ends) in enumerate(pieces):
            for key, direction in ends:
                incident[key].append((i, direction))
        remaining = set(range(len(pieces)))
        while remaining:
            root = min(remaining)
            remaining.remove(root)
            group = [root]
            for i in group:
                for key, direction in pieces[i][1]:
                    for j, other in incident[key]:
                        if j in remaining and orient_delta(direction, other, 360) >= 160:
                            remaining.remove(j)
                            group.append(j)
            spans.append((union_all([pieces[i][0] for i in group]), road))
    return errors, spans


def crosses_site(span, road, allowed, scale):
    if road != "arterial":
        return False
    line = LineString(allowed["coordinates"])
    if span.difference(line.buffer(12 / scale)).length > 1e-5:
        return False
    if any(span.distance(Point(bank)) > 12 / scale for bank in allowed["span"]):
        return False
    ends = list(parts(span, "LineString"))
    longest = max(ends, key=lambda edge: edge.length)
    return orient_delta(line_bearing(longest), line_bearing(line), 180) <= 12


def score(graph, site):
    started = time.perf_counter()
    blocks = measure_blocks(graph, site)
    grains, contacts = find_grains(graph, site)
    centrality, roots = edge_betweenness(graph)
    spacing = spacing_samples(graph, site)
    tiger_spacing = tiger_arterial_spacing(graph, site) if site.is_reference else []
    errors, spans = water_errors(graph, site)
    matched = [tuple(a["id"] for a in site.bridge_sites if crosses_site(span, road, a, site.scale))
               for span, road in spans]
    boundary = union_all([line for lines in contacts.values() for line in lines])
    band = boundary.buffer(25 / site.scale)
    dense = union_all([area for area, tag in site.districts.values()
                       if tag in ("dense", "retail")]).intersection(site.land)
    prepare(dense)
    junctions = [(node, Point(p), len(graph.adj[node])) for node, p in graph.nodes.items()]
    junctions.sort(key=lambda item: (item[1].x, item[1].y, str(item[0])))
    scale = site.scale
    acceptable = [0, 45, math.degrees(math.atan(1/2)), math.degrees(math.atan(1/3))]
    acceptable += [-a for a in acceptable]
    components = []
    seen = set()
    for root in graph.nodes:
        if root in seen:
            continue
        ids = set()
        queue = [root]
        seen.add(root)
        for node in queue:
            for neighbor, index in graph.adj[node]:
                ids.add(index)
                if neighbor not in seen:
                    seen.add(neighbor)
                    queue.append(neighbor)
        components.append(ids)
    components.sort(key=lambda ids: (-sum(graph.edges[i].line.length for i in sorted(ids)), min(ids)))
    component_ids = {edge: component for component, ids in enumerate(components) for edge in ids}
    all_edges = STRtree([e.line for e in graph.edges])
    main_edges = STRtree([graph.edges[i].line for i in sorted(components[0])] if components else [])
    reach = []
    unserved = []
    for land_piece in parts(site.land, "Polygon"):
        main_hits = main_edges.query(land_piece, predicate="intersects")
        if len(main_hits):
            reach.append(reached_area(land_piece, main_edges.geometries[main_hits], REACH_METRES / scale))
        if not any(graph.edges[i].line.intersection(land_piece).length
                   for i in all_edges.query(land_piece, predicate="intersects")):
            unserved.append(land_piece)
    reachable = union_all(reach)
    unserved_land = union_all(unserved)
    eligible_land = site.land.difference(union_all(site.parks))
    coverage = reached_area(eligible_land, [edge.line for edge in graph.edges], COVERAGE_METRES / scale)
    continuous = grid_continuity(graph, site, eligible_land)
    prepare(coverage)

    def region(area, tag, whole, node_ids):
        prepare(area)
        source_indices = []
        lines = []
        angles = []
        curved = []
        lengths = []
        region_components = set()
        class_lengths = defaultdict(float)
        frontage = stress = 0
        for i, edge in enumerate(graph.edges):
            line = edge.line
            if whole or area.covers(line.interpolate(0.5, normalized=True)):
                source_indices.append(i)
                lengths.append(line.length * scale)
                chord = Point(line.coords[0]).distance(Point(line.coords[-1]))
                if chord > 0:
                    curved.append(line.length / chord)
            if whole or area.covers(line):
                local = line
            elif area.intersects(line):
                local = line.intersection(area)
            else:
                continue
            for piece in parts(local, "LineString"):
                if piece.length > 0:
                    region_components.add(component_ids[i])
                lines.append(piece)
                class_lengths[edge.road] += piece.length
                if piece.coords[0] != piece.coords[-1]:
                    angles.append(line_bearing(piece))
                else:
                    # A closed loop has no chord. Use its shape tangents.
                    angles.extend(theta for _, theta, _ in tangents(piece))
                target = None
                if (whole or tag in ("dense", "retail")) and dense.intersects(piece):
                    target = piece if dense.covers(piece) else piece.intersection(dense)
                if target is not None:
                    for fragment in parts(target, "LineString"):
                        for _, theta, length in tangents(fragment):
                            frontage += length
                            if min(orient_delta(theta, a) for a in acceptable) > ANGLE_TOLERANCE:
                                stress += length
        n = len(node_ids)
        count = defaultdict(int)
        buffer_hits = water_junctions = covered_junctions = 0
        for _, p, degree in node_ids:
            count[degree] += 1
            if degree >= 3:
                buffer_hits += site.buffer.covers(p)
                water_junctions += site.water.contains(p)
                covered_junctions += coverage.covers(p)
        land_area = area.intersection(site.land).area
        area_km = land_area * scale**2 / 1e6
        eligible_area = eligible_land.intersection(area).area
        covered_area = coverage.intersection(area).area
        covered_km2 = covered_area * scale**2 / 1e6
        coverage_share = ratio(covered_area, eligible_area)
        spacing_supported = coverage_share is not None and coverage_share >= SPACING_MIN_COVERAGE
        face = [b for b in blocks if whole or area.covers(b.centre)]
        nearby = [(a, m) for p, a, m in spacing if whole or area.covers(p)]
        total_length = sum(class_lengths.values())
        line_tree = STRtree(lines)
        local_grains = []
        for g in grains:
            patch = g.polygon.intersection(area)
            prepare(patch)
            bearings = []
            weight = 0
            for idx in line_tree.query(patch, predicate="intersects"):
                line = lines[idx]
                local = line if patch.covers(line) else line.intersection(patch)
                for piece in parts(local, "LineString"):
                    if piece.length > 1e-6:
                        weight += piece.length
                        if piece.coords[0] != piece.coords[-1]:
                            bearings.append(line_bearing(piece))
                        else:
                            bearings.extend(theta for _, theta, _ in tangents(piece))
            if weight >= max(total_length * GRAIN_MIN_SHARE, 200 / scale):
                local_grains.append((g, weight, order(bearings)[1]))
        grained = union_all([g.polygon for g, _, _ in local_grains])
        prepare(grained)
        grained_lines = [line if grained.covers(line) else line.intersection(grained)
                         for line in lines if grained.intersects(line)]
        grain_length = sum(line.length for line in grained_lines)
        boundary_length = sum(line.intersection(band).length for line in grained_lines) if not band.is_empty else 0
        differences = [orient_delta(grains[a].angle, grains[b].angle)
                       for (a, b), borders in contacts.items()
                       if any(line.intersection(area).length > 0 for line in borders)]
        local_parks = [p.intersection(area) for p in site.parks if p.intersects(area)]
        park_sizes = [p.area * scale**2 / 1e4 for p in local_parks if p.area * scale**2 >= 1]
        region_spans = [i for i, (span, _) in enumerate(spans)
                        if whole or span.intersection(area).length > 0]
        h, phi = order(angles)
        result = {
            "land_km2": area_km, "nodes": n,
            "connected_components": len(components) if whole else len(region_components),
            "unserved_land_ha": unserved_land.intersection(area).area * scale**2 / 1e4,
            "unreached_land_share": ratio(max(0, land_area - reachable.intersection(area).area), land_area),
            "coverage_share": coverage_share, "covered_km2": covered_km2,
            "grid_continuity_share": ratio(continuous.intersection(area).area, eligible_area),
            "intersections_km2": ratio(covered_junctions, covered_km2),
            "intersections_eligible_km2": ratio(covered_junctions, eligible_area * scale**2 / 1e6),
            "share_4way": ratio(count[4], n), "share_3way": ratio(count[3], n),
            "share_dead_end": ratio(count[1], n), "mean_degree": avg(degree for _, _, degree in node_ids),
            "segments": len(lengths), "mean_segment_m": avg(lengths), "median_segment_m": med(lengths),
            "circuity": avg(curved), "blocks": len(face),
            "median_block_ha": med(b.polygon.area * scale**2 / 1e4 for b in face),
            "median_block_short_m": med(b.short * scale for b in face),
            "median_block_long_m": med(b.long * scale for b in face),
            "median_block_aspect": med(b.long / b.short for b in face),
            "thin_block_share": ratio(sum(2*b.polygon.area/b.polygon.length * scale < THIN_BLOCK_METRES
                                          for b in face), len(face)),
            "street_spacing_m": med(v for normal, _ in nearby for v in normal) if spacing_supported else None,
            "arterial_spacing_m": (weighted_median((gap, weight) for line, gap, _, _, weight in tiger_spacing
                                                   if whole or area.covers(Point(line.coords[0])))
                                   if site.is_reference else med(v for _, main in nearby for v in main))
                                  if spacing_supported else None,
            "entropy_nats": h, "order_phi": phi, "grains": len(local_grains),
            "grain_order_phi": ratio(sum(phi * length for _, length, phi in local_grains if phi is not None),
                                     sum(length for _, length, phi in local_grains if phi is not None)),
            "dominant_grain_share": ratio(max((length for _, length, _ in local_grains), default=0), total_length),
            "grain_coherence": ratio(sum(g.coherence * length for g, length, _ in local_grains),
                                     sum(length for _, length, _ in local_grains)),
            "grain_coverage": ratio(grain_length, total_length),
            "grain_boundary_interior": ratio(boundary_length, max(0, grain_length - boundary_length)),
            "grain_neighbor_delta_deg": avg(differences),
            "betweenness_gini": gini(centrality[i] for i in source_indices),
            "park_share": ratio(union_all(local_parks).area, land_area),
            "median_park_ha": med(park_sizes),
            "non_bridge_water_edges": sum(whole or any(p.intersection(area).length > 0 for p in pieces)
                                          for _, pieces in errors),
            "junctions_in_buffer": int(buffer_hits), "junctions_in_water": int(water_junctions),
            "bridges": len(region_spans), "bridge_budget": site.bridge_budget,
            "bridge_sites_used": len({name for i in region_spans for name in matched[i]})
                                 if site.bridge_budget is not None else None,
            "bridges_off_site": sum(not matched[i] for i in region_spans)
                                if site.bridge_budget is not None else None,
            "angle_stress": ratio(stress, frontage),
        }
        result.update({f"mileage_{road}": ratio(class_lengths[road], total_length) for road in CLASSES})
        return result

    eligible = [entry for entry in junctions if entry[0] not in graph.clipped and entry[2] != 2]
    city = region(site.extent, "whole", True, eligible)
    reports = {"whole city": {"band": "whole", **city}}
    assigned = defaultdict(list)
    for entry in eligible:
        for name, (area, _) in site.districts.items():
            if area.covers(entry[1]):
                assigned[name].append(entry)
                break
        else:
            # District boundaries follow land. Attribute wet junctions by nearest district.
            if site.districts:
                name = min(site.districts, key=lambda n: site.districts[n][0].distance(entry[1]))
                if site.water.covers(entry[1]):
                    assigned[name].append(entry)
    for name, (area, tag) in site.districts.items():
        reports[name] = {"band": tag, **region(area, tag, False, assigned[name])}
    result = {"graph_sha256": graph.hash, "planning_seconds": graph.seconds,
              "metrics_seconds": time.perf_counter() - started, "centrality_roots": roots,
              "angle_tolerance_degrees": ANGLE_TOLERANCE,
              "metres_per_unit": scale, "districts": reports}
    if site.bridge_budget is not None:
        result["candidate_checks"] = {
            "one_connected_network": city["connected_components"] == 1,
            "zero_water_errors": all(city[k] == 0 for k in ("non_bridge_water_edges", "junctions_in_buffer",
                                                           "junctions_in_water", "bridges_off_site")),
            "within_bridge_budget": city["bridges"] <= site.bridge_budget,
            "coverage_at_least_95_percent": (city["coverage_share"] or 0) >= COVERAGE_GOAL,
        }
    return result, blocks, grains, errors, spans
