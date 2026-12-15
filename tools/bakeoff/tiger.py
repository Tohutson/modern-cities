"""Import 2025 Census TIGER/Line EDGES, AREAWATER and AREALM."""
from collections import defaultdict
from pathlib import Path
import re
import time
from urllib.request import urlretrieve

import pyproj
import shapefile
from shapely.geometry import LineString, Point, mapping, shape
from shapely.ops import substring, transform
from shapely import make_valid, union_all

from model import collapse, disk, district, edge_row, graph_payload, parts, write

REFERENCES = (
    ("chicago", "Chicago Loop, Illinois", "17031", -87.6298, 41.8793, "dense"),
    ("portland", "Inner Southeast Portland, Oregon", "41051", -122.6257, 45.5162, "prewar"),
    ("irvine", "Woodbridge, Irvine, California", "06059", -117.8013, 33.6721, "postwar"),
    ("pittsburgh", "Pittsburgh at the Three Rivers, Pennsylvania", "42003", -80.0033, 40.4420, "whole"),
)

ROADS = {"S1100": "arterial", "S1200": "collector", "S1400": "local", "S1630": "local",
         "S1640": "local"}
PARKS = {"K2180", "K2190", "K2191", "K2193", "K2194", "K2195", "K2196", "K2197"}


def download(cache, code, layer):
    cache.mkdir(parents=True, exist_ok=True)
    path = cache / f"{code}-{layer}.zip"
    if not path.exists():
        url = f"https://www2.census.gov/geo/tiger/TIGER2025/{layer.upper()}/tl_2025_{code}_{layer}.zip"
        pending = path.with_suffix(".download")
        urlretrieve(url, pending)
        pending.rename(path)
    return path


def records(cache, code, layer, bounds):
    with shapefile.Reader(str(download(cache, code, layer)), encodingErrors="replace") as reader:
        yield from reader.iterShapeRecords(bbox=bounds)


def read_polygons(cache, code, layer, bounds, project, extent, codes=None):
    for record in records(cache, code, layer, bounds):
        category = record.record["MTFCC"]
        if codes is None or category in codes:
            geom = make_valid(transform(project, shape(record.shape.__geo_interface__)))
            for polygon in parts(geom.intersection(extent), "Polygon"):
                yield polygon, category


def read_roads(cache, county, bounds, project, extent):
    edges = []
    clipped = set()
    arterials = defaultdict(list)
    anchor = {}

    def node(tnid, coordinate):
        # Use the topological ID where supplied and preserve grade-separated crossings.
        key = str(tnid) if tnid else f"point:{coordinate}"
        return key, anchor.setdefault(key, coordinate)

    for record in records(cache, county, "edges", bounds):
        fields = record.record
        road = ROADS.get(fields["MTFCC"])
        if fields["ROADFLG"] != "Y" or road is None:
            continue
        lines = list(parts(transform(project, shape(record.shape.__geo_interface__)), "LineString"))
        for k, whole in enumerate(lines):
            for j, piece in enumerate(parts(whole.intersection(extent), "LineString")):
                if piece.length < 0.01:
                    continue
                coords = [tuple(round(v, 5) for v in p) for p in piece.coords]
                a = f"clip:{fields['TLID']}:{k}:{j}:0"
                b = f"clip:{fields['TLID']}:{k}:{j}:1"
                if Point(piece.coords[0]).distance(Point(whole.coords[0])) < 0.001:
                    a, coords[0] = node(fields["TNIDF"] if k == 0 else None, coords[0])
                else:
                    clipped.add(a)
                if Point(piece.coords[-1]).distance(Point(whole.coords[-1])) < 0.001:
                    b, coords[-1] = node(fields["TNIDT"] if k == len(lines)-1 else None, coords[-1])
                else:
                    clipped.add(b)
                edges.append(edge_row(a, b, coords, road))
                if fields["MTFCC"] == "S1200":
                    name = fields["FULLNAME"].lower().strip()
                    name = re.sub(r"^(n|s|e|w|north|south|east|west) ", "", name)
                    if name:
                        arterials[name].append(coords)
    return collapse(edges, clipped), clipped, arterials


def reference_bridge_intervals(line, water):
    # TIGER has no reliable crossing inventory. Infer a span only when there is dry road
    # on both sides of a substantial contiguous wet interval.
    found = []
    for wet in parts(line.intersection(water), "LineString"):
        start, end = sorted(line.project(Point(p), normalized=True)
                            for p in (wet.coords[0], wet.coords[-1]))
        if wet.length >= 10 and start * line.length > 2 and (1 - end) * line.length > 2:
            before = substring(line, start * line.length - 2, start * line.length - 1)
            after = substring(line, end * line.length + 1, end * line.length + 2)
            if not before.intersects(water) and not after.intersects(water):
                found.append((start, end))
    return sorted(found)


def make_reference(cache, output, spec):
    key, name, county, lon, lat, band = spec
    # Local azimuthal equidistant projection gives a true 2 km radial selection.
    crs = f"+proj=aeqd +lat_0={lat} +lon_0={lon} +datum=WGS84 +units=m"
    transformer = pyproj.Transformer.from_crs(4269, crs, always_xy=True)

    def project(x, y):
        east, north = transformer.transform(x, y)
        return east, [-v for v in north] if hasattr(north, "__iter__") else -north
    inverse = pyproj.Transformer.from_crs(crs, 4269, always_xy=True).transform
    extent = disk(2000)
    x0, y0 = inverse(-2010, -2010)
    x1, y1 = inverse(2010, 2010)
    bounds = x0, y0, x1, y1
    water = union_all([p for p, _ in read_polygons(cache, county, "areawater", bounds, project, extent)])
    land = extent.difference(water)
    shore = water.boundary.difference(extent.boundary.buffer(0.02)) if not water.is_empty else LineString()
    parks = [polygon.intersection(land)
             for polygon, _ in read_polygons(cache, county[:2], "arealm", bounds, project, extent, PARKS)]
    parks = [p for p in parks if p.area > 0]

    started = time.perf_counter()
    edges, clipped, arterials = read_roads(cache, county, bounds, project, extent)
    if key == "chicago" and "us hwy 41" in arterials:
        # The route-number label and the street name describe the same corridor.
        arterials["lake shore dr"].extend(arterials.pop("us hwy 41"))
    for edge in edges:
        line = LineString(edge["coordinates"])
        if line.intersects(water):
            edge["bridges"] = reference_bridge_intervals(line, water)
    seconds = time.perf_counter() - started
    path = output / key
    path.mkdir(parents=True, exist_ok=True)
    write(path / "graph.json", {**graph_payload(edges, seconds, clipped), "spacing_arterials": arterials})
    write(path / "site.json", {"version": 1, "name": name, "radius": 2000, "metres_per_unit": 1,
          "source": {"vintage": 2025, "county": county, "centre_lon_lat": [lon, lat],
                     "layers": ["EDGES", "AREAWATER", "AREALM"]},
          "land": mapping(land), "water": mapping(water),
          "shores": [{"line": mapping(piece), "kind": "reference", "width": None}
                     for piece in parts(shore, "LineString")],
          "shore_buffer": 15, "buffer": mapping(shore.buffer(15).intersection(extent)),
          "parks": [mapping(p) for p in parks],
          "districts": [district("reference", extent, band)] if band != "whole" else [],
          "bridge_sites": [], "bridge_budget": None})
