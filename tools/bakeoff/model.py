"""Shared geometries and the versioned bake-off interchange format."""
from collections import defaultdict
from dataclasses import dataclass
from hashlib import sha256
import json
import math
from pathlib import Path

from shapely import union_all
from shapely.geometry import LineString, Point, mapping, shape
from shapely.ops import substring

CLASSES = ("arterial", "collector", "local")


def parts(geometry, kind):
    if geometry.is_empty:
        return
    if geometry.geom_type == kind:
        yield geometry
    elif hasattr(geometry, "geoms"):
        for member in geometry.geoms:
            yield from parts(member, kind)


def read(path):
    return json.loads(Path(path).read_text())


def write(path, data):
    Path(path).write_text(json.dumps(data, separators=(",", ":"), allow_nan=False) + "\n")


def disk(radius):
    return Point(0, 0).buffer(radius, quad_segs=256)


@dataclass(frozen=True)
class Edge:
    start: str
    end: str
    road: str
    line: LineString
    bridges: tuple

    def bridge_lines(self):
        return [substring(self.line, a, b, normalized=True) for a, b in self.bridges]


class Graph:
    def __init__(self, payload):
        if payload["version"] != 1:
            raise ValueError("Unsupported graph version")
        self.seconds = payload.get("planning_seconds")
        self.spacing_arterials = {name: [LineString(coords) for coords in lines]
                                  for name, lines in payload.get("spacing_arterials", {}).items()}
        self.nodes = {}
        self.adj = defaultdict(list)
        edges = []
        for row in payload["edges"]:
            coords = tuple(tuple(map(float, p)) for p in row["coordinates"])
            coords = tuple(tuple(0.0 if v == 0 else v for v in p) for p in coords)
            a, b = row["nodes"]
            bridges = tuple(sorted(tuple(pair) for pair in row.get("bridges", [])))
            if coords > coords[::-1]:
                a, b, coords = b, a, coords[::-1]
                bridges = tuple((round(1-y, 12), round(1-x, 12)) for x, y in reversed(bridges))
            else:
                bridges = tuple((round(x, 12), round(y, 12)) for x, y in bridges)
            road = row["class"]
            if road not in CLASSES or len(coords) < 2 or any(
                    len(p) != 2 or not all(map(math.isfinite, p)) for p in coords):
                raise ValueError(f"Invalid edge {row}")
            length = LineString(coords).length
            if length == 0 or any(not 0 <= lo < hi <= 1 for lo, hi in bridges):
                raise ValueError(f"Invalid length or bridge interval {row}")
            for key, point in ((a, coords[0]), (b, coords[-1])):
                if self.nodes.setdefault(key, point) != point:
                    raise ValueError(f"Conflicting coordinates for node {key}")
            edges.append((coords, road, bridges, a, b))
        edges.sort(key=lambda e: e[:3])
        self.edges = [Edge(a, b, road, LineString(coords), bridges)
                      for coords, road, bridges, a, b in edges]
        for index, edge in enumerate(self.edges):
            self.adj[edge.start].append((edge.end, index))
            self.adj[edge.end].append((edge.start, index))
        self.clipped = set(payload.get("clipped_nodes", []))
        if self.clipped - self.nodes.keys():
            raise ValueError("Unknown clipped node")
        # Hash geometry and topology independently of source IDs, edge order and direction.
        incident = {node: [] for node in self.nodes}
        for index, (coords, _, _, a, b) in enumerate(edges):
            incident[a].append((index, 0 if coords != coords[::-1] else 2))
            incident[b].append((index, 1 if coords != coords[::-1] else 2))
        topology = sorted((self.nodes[node], sorted(ends), node in self.clipped)
                          for node, ends in incident.items())
        digest = json.dumps(([edge[:3] for edge in edges], topology), separators=(",", ":"))
        self.hash = sha256(digest.encode()).hexdigest()


def graph_payload(edges, planning_seconds=None, clipped=()):
    return {"version": 1, "planning_seconds": planning_seconds, "clipped_nodes": sorted(clipped),
            "edges": edges}


def edge_row(a, b, coordinates, road, bridges=()):
    return {"nodes": [a, b], "coordinates": list(coordinates), "class": road, "bridges": list(bridges)}


class Site:
    def __init__(self, payload):
        if payload["version"] != 1:
            raise ValueError("Unsupported site version")
        self.name = payload["name"]
        self.is_reference = "source" in payload
        self.radius = payload["radius"]
        self.scale = payload["metres_per_unit"]
        if self.scale <= 0 or self.radius <= 0:
            raise ValueError("Site radius and scale must be positive")
        self.extent = disk(self.radius)
        self.land = shape(payload["land"])
        self.water = shape(payload["water"])
        self.shores = [(shape(row["line"]), row["kind"], row["width"]) for row in payload["shores"]]
        self.buffer_width = payload["shore_buffer"]
        self.buffer = shape(payload["buffer"])
        self.parks = [shape(park) for park in payload["parks"]]
        self.districts = {row["name"]: (shape(row["area"]), row["band"]) for row in payload["districts"]}
        self.bridge_sites = payload["bridge_sites"]
        self.bridge_budget = payload["bridge_budget"]


    def validate_bridges(self):
        if not self.bridge_sites:
            return
        park = union_all(self.parks)
        safe = self.land.difference(self.buffer.buffer(1 / self.scale)).difference(park.buffer(0.1 / self.scale))
        parcels = sorted(parts(safe, "Polygon"), key=lambda polygon: -polygon.area)
        connected = {0}
        links = {}
        tolerance = 0.01 / self.scale
        for row in self.bridge_sites:
            name = row["id"]
            axis = LineString(row["coordinates"])
            span = LineString(row["span"])
            approaches = axis.difference(span.buffer(tolerance))
            if (row["road_class"] != "arterial" or park.intersects(axis)
                    or approaches.intersection(self.water).length > tolerance
                    or not axis.buffer(tolerance).covers(span)
                    or span.difference(self.water.buffer(tolerance)).length > tolerance):
                raise ValueError(f"{name} must cross only its designated water span and avoid the park")
            # The tips anchor the approaches beyond the shore buffer on separate parcels.
            landings = []
            for tip in (axis.coords[0], axis.coords[-1]):
                point = Point(tip)
                parcel = next((i for i, polygon in enumerate(parcels) if polygon.covers(point)), None)
                if parcel is None:
                    raise ValueError(f"{name} approach must end on buildable land outside the shore buffer")
                landings.append(parcel)
            if landings[0] == landings[1]:
                raise ValueError(f"{name} must connect distinct buildable parcels")
            links[name] = set(landings)
        while True:
            reachable = connected | {parcel for ends in links.values() if ends & connected for parcel in ends}
            if reachable == connected:
                break
            connected = reachable
        for name, ends in links.items():
            if not ends <= connected:
                raise ValueError(f"{name} has an approach unreachable from the main land parcel")


def district(name, area, band):
    return {"name": name, "area": mapping(area), "band": band}


def collapse(edges, clipped):
    """Join same-class degree-two edges while preserving shape and bridge intervals."""
    adjacent = defaultdict(list)
    for i, edge in enumerate(edges):
        for node in edge["nodes"]:
            adjacent[node].append(i)
    stops = set(clipped)
    for node, indices in adjacent.items():
        if len(indices) != 2 or edges[indices[0]]["class"] != edges[indices[-1]]["class"]:
            stops.add(node)

    visited = set()

    def walk(node, index):
        start = node
        road = edges[index]["class"]
        coords = []
        bridges = []
        total = 0
        while index not in visited:
            visited.add(index)
            a, b = edges[index]["nodes"]
            sequence = edges[index]["coordinates"]
            intervals = edges[index]["bridges"]
            if node == b and a != b:
                a, b = b, a
                sequence = sequence[::-1]
                intervals = [(1-hi, 1-lo) for lo, hi in reversed(intervals)]
            length = LineString(sequence).length
            bridges.extend((total + lo*length, total + hi*length) for lo, hi in intervals)
            total += length
            coords.extend(sequence if not coords else sequence[1:])
            node = b
            if node in stops:
                break
            next_edges = [other for other in adjacent[node] if other not in visited]
            if not next_edges:
                break
            index = next_edges[0]
        return edge_row(start, node, coords, road, [(lo/total, hi/total) for lo, hi in bridges])

    reduced = [walk(node, i) for node in sorted(stops) for i in adjacent[node] if i not in visited]
    reduced.extend(walk(row["nodes"][0], i) for i, row in enumerate(edges) if i not in visited)
    return reduced
