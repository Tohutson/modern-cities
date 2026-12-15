"""Freeze the selected preview terrain, district boundaries and bridge approaches."""
import math
from pathlib import Path

from shapely import STRtree, union_all
from shapely.geometry import LineString, Point, Polygon, box, mapping
from shapely.ops import substring

from model import Site, collapse, disk, district, edge_row, graph_payload, parts, read, write

BUFFER = 15


def tagged_water(raw, extent):
    x, z = raw["site"]["x"], raw["site"]["z"]

    def coords(points):
        return [(p["x"] - x, p["z"] - z) for p in points]

    plan = raw["water"]
    centreline = LineString(coords(plan["river"]))
    river = centreline.buffer(plan["riverWidth"] / 2, quad_segs=16)
    sources = {"riverbank": river, "lake": Polygon(coords(plan["lake"]))}
    step = raw["sampleStep"]
    for kind in ("coast", "lake", "riverbank"):
        wet = [box(run["x"] - step/2, run["z"] - step/2,
                   run["x"] + step*(run["count"] - 0.5), run["z"] + step/2)
               for run in raw["vanillaWater"] if run["kind"] == kind]
        sources[kind] = union_all(wet + ([sources[kind]] if kind in sources else []))
    full_water = union_all(list(sources.values()))
    water = full_water.intersection(extent)
    shoreline = full_water.boundary.intersection(extent)
    # Raster cells at the survey boundary can leave a false open-water rim. Cut
    # shore measurements back a lattice cell at the boundary.
    shoreline = shoreline.intersection(extent.buffer(-step))
    fronts = []
    for kind in ("coast", "lake", "riverbank"):
        if sources[kind].is_empty:
            continue
        support = sources[kind].boundary.buffer(0.005)
        shore = shoreline.intersection(support)
        shoreline = shoreline.difference(support)
        fronts.extend((line, kind) for line in parts(shore, "LineString") if line.length > 0.05)
    return centreline, water, fronts


def sections(fronts, wet, extent):
    """Width from the connected wet part of a normal transect at each shore stretch."""
    for line, kind in fronts:
        count = max(1, math.ceil(line.length / 48))
        width_line = line.simplify(5)
        for i in range(count):
            a, b = (i / count, (i+1) / count)
            section = substring(line, a, b, normalized=True)
            p = section.interpolate(0.5, normalized=True)
            distance = width_line.project(p)
            u = width_line.interpolate(max(0, distance - 15))
            v = width_line.interpolate(min(width_line.length, distance + 15))
            dx, dy = v.x-u.x, v.y-u.y
            gap = math.hypot(dx, dy)
            width = None
            limited = False
            if gap:
                nx, ny = -dy/gap, dx/gap
                probe = LineString([(p.x-nx*4000, p.y-ny*4000), (p.x+nx*4000, p.y+ny*4000)])
                # With sliver-sized gaps from polygon overlay, join transect pieces
                # that almost meet at the sampled bank.
                nearby = [piece for piece in parts(probe.intersection(wet), "LineString")
                          if piece.distance(p) < 0.1]
                if nearby:
                    widest = max(nearby, key=lambda piece: piece.length)
                    width = round(widest.length, 1)
                    limited = any(Point(pt).distance(extent.boundary) < 9 for pt in
                                  (widest.coords[0], widest.coords[-1]))
            yield section, {"kind": kind, "width": width, "width_is_lower_bound": limited,
                            "width_interpolated": False, "line": mapping(section)}


def measured_shores(fronts, water, extent):
    entries = list(sections(fronts, water, extent))
    for kind in ("coast", "lake", "riverbank"):
        same_kind = [(line, row) for line, row in entries if row["kind"] == kind]
        measured = [(line, row) for line, row in same_kind if row["width"] is not None]
        if not measured:
            continue
        tree = STRtree([line for line, _ in measured])
        for line, row in same_kind:
            if row["width"] is None:
                _, nearest = measured[tree.nearest(line)]
                row["width"] = nearest["width"]
                row["width_is_lower_bound"] = nearest["width_is_lower_bound"]
                row["width_interpolated"] = True
    return [row for _, row in entries]


def make_site(raw_path, output, bridge_layout, site_only=False):
    raw = read(raw_path)
    data = site_payload(raw, read(bridge_layout))
    Site(data).validate_bridges()
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    write(output / "site.json", data)
    if not site_only:
        write(output / "graph.json", baseline_graph(raw))


def site_payload(raw, layout):
    config = raw["site"]
    radius = config["radius"]
    extent = disk(radius)
    river, water, fronts = tagged_water(raw, extent)
    land = extent.difference(water)
    shore_buffer = union_all([line for line, _ in fronts]).buffer(BUFFER).intersection(extent)
    # Use a central mixed-use spine with a waterfront park to its south.
    # These are exhaustive planning districts. The land mask is stored separately.
    park = Polygon([(-400, 310), (880, 275), (1130, 700), (830, 1080), (-390, 900)])
    core = box(-580, -640, 645, 310).difference(park)
    strip = box(-1210, -275, 1290, 525).difference(park.union(core))
    remaining = extent.difference(union_all([park, core, strip]))
    prewar = remaining.intersection(box(-radius, -radius, radius, 400))
    postwar = remaining.difference(prewar)
    park = park.intersection(extent)
    park_land = park.intersection(land)

    return {
        "version": 1, "name": layout.get("site_name", f"Modern Cities baseline · seed {raw['seed']}"),
        "seed": raw["seed"], "world_origin_xz": [config["x"], config["z"]],
        "sample_step": raw["sampleStep"], "radius": radius, "metres_per_unit": 1,
        "river_width": raw["water"]["riverWidth"], "river_centreline": mapping(river),
        "land": mapping(land), "water": mapping(water), "shore_buffer": BUFFER,
        "buffer": mapping(shore_buffer), "shores": measured_shores(fronts, water, extent),
        "parks": [mapping(park_land)],
        "districts": [district(name, geometry.intersection(extent), band) for name, geometry, band in (
            ("Dense core", core, "dense"), ("Commercial strip", strip, "retail"),
            ("Pre-war residential", prewar, "prewar"), ("Post-war residential", postwar, "postwar"),
            ("Park", park, "park"))],
        "bridge_sites": layout["bridge_sites"], "bridge_budget": layout["bridge_budget"],
    }


def baseline_graph(raw):
    config = raw["site"]
    rows = []
    for street in raw["streets"]:
        points = [(street[k]["x"] - config["x"], street[k]["z"] - config["z"]) for k in ("start", "end")]
        rows.append(edge_row(str(points[0]), str(points[1]), points, street["streetClass"].lower(),
                             [(b["start"], b["end"]) for b in street["bridges"]]))
    return graph_payload(collapse(rows, ()), raw["planningSeconds"])
