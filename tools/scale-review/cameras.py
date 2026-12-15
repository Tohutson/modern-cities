"""Select six review cameras from the exported plan and the saved layout."""
from collections import defaultdict
import gzip
import json
import math
from pathlib import Path
import struct
import sys

def point(record):
    return record["x"], record["z"]


class Layout:
    def __init__(self, path):
        self.data = gzip.decompress(path.read_bytes())
        version, self.x, self.z, self.radius, blend = struct.unpack_from(">5i", self.data)
        if version < 4:
            raise ValueError("Expected a layout with a variable-width blend")
        self.extent = self.radius + blend
        self.width = 2 * self.extent + 1
        self.data_start = 20 + 64

    def height(self, spot):
        x, z = map(math.floor, spot)
        index = (z - self.z + self.extent) * self.width + x - self.x + self.extent
        _, water, grade, surface = struct.unpack_from(">4h", self.data, self.data_start + 8 * index)
        ground = surface / 2 if self.paving(spot) else grade + 1
        return max(ground, water + 1)

    def paving(self, spot):
        x, z = map(math.floor, spot)
        index = (z - self.z + self.extent) * self.width + x - self.x + self.extent
        return self.data[self.data_start + 8 * self.width**2 + index]


def midway(a, b, fraction=0.5):
    return tuple(first + (second - first) * fraction for first, second in zip(a, b))


def yaw(source, target):
    return math.degrees(math.atan2(source[0] - target[0], target[1] - source[1]))


def camera(name, layout, spot, target, lift, pitch, marker=None):
    fields = [name, f"{spot[0]:.2f}", f"{layout.height(spot) + lift:.2f}", f"{spot[1]:.2f}",
              f"{yaw(spot, target):.2f}", f"{pitch:.2f}"]
    if marker is not None:
        mx, mz = map(math.floor, marker)
        positions = [(mx + dx, mz + dz) for dx in range(-2, 3) for dz in range(-2, 3)]
        px, pz = min((where for where in positions if float(layout.height(where)).is_integer()),
                    key=lambda where: math.dist(marker, where), default=(mx, mz))
        floor = math.ceil(layout.height((px, pz)))
        fields.extend(map(str, (px, floor, pz)))
    return " ".join(fields)


def road_view(name, layout, street):
    a, b = map(point, (street["start"], street["end"]))
    dx, dz = (end - start for start, end in zip(a, b))
    length = math.hypot(dx, dz)
    spot = midway(a, b, 0.42 if name == "downtown-arterial" else 0.29)
    target = midway(a, b, 0.9)
    offset = 7 if street["streetClass"] == "ARTERIAL" else 3
    marker = spot[0] + (7 * dx - offset * dz) / length, spot[1] + (7 * dz + offset * dx) / length
    return camera(name, layout, spot, target, 0.1, 4, marker)


def cameras(plan, layout):
    centre = point(plan["site"])
    radius = layout.radius
    streets = plan["streets"]
    blocks = plan["blocks"]
    ends = defaultdict(list)
    for street in streets:
        a, b = map(point, (street["start"], street["end"]))
        ends[a].append(street)
        ends[b].append(street)
    edges = defaultdict(set)
    for block in blocks:
        vertices = list(map(point, block["boundary"]))
        for a, b in zip(vertices, vertices[1:] + vertices[:1]):
            edges[tuple(sorted((a, b)))].add(block["district"])
    boundary = [
        (math.dist(a, b), midway(a, b), a, b) for (a, b), districts in edges.items()
        if "CENTRE" in districts and len(districts) > 1
    ]
    if boundary:
        _, district, district_a, district_b = max(boundary)
        district_view = midway(district_a, district_b, 0.08)
    else:
        district = min(
            (point(vertex) for block in blocks if block["district"] == "CENTRE" for vertex in block["boundary"]),
            key=lambda vertex: abs(math.dist(vertex, centre) - radius * 0.4),
        )
        district_view = midway(district, centre, 0.12)
    dry = [street for street in streets if not street["bridges"]]
    def length(street):
        return math.dist(point(street["start"]), point(street["end"]))

    arterial = max((street for street in dry if street["streetClass"] == "ARTERIAL" and
                    0.12 < math.dist(midway(point(street["start"]), point(street["end"])), centre) / radius < 0.25),
                   key=length)

    local = max((street for street in dry if street["streetClass"] == "LOCAL" and
                 0.42 < math.dist(midway(point(street["start"]), point(street["end"])), centre) / radius < 0.78),
                key=length)

    junctions = [(node, legs) for node, legs in ends.items()
                 if len(legs) >= 3 and all(not leg["bridges"] for leg in legs)
                 and any(leg["streetClass"] == "ARTERIAL" for leg in legs)]
    node, legs = min(junctions, key=lambda entry: math.dist(entry[0], centre))
    a, b = map(point, (max(legs, key=length)["start"], max(legs, key=length)["end"]))
    approach = b if a == node else a
    spot = midway(node, approach, min(14 / math.dist(node, approach), 0.7))
    dx, dz = (end - start for start, end in zip(spot, node))
    depth = math.dist(spot, node)
    marker = spot[0] + (7 * dx - 5 * dz) / depth, spot[1] + (7 * dz + 5 * dx) / depth

    fringe = min((point(street["end"]) for street in dry),
                 key=lambda end: abs(math.dist(end, centre) - 0.965 * radius))
    fringe_view = midway(fringe, centre, 0.075)
    overhead_centre = centre[0] - 14, centre[1] + 52
    return [
        camera("over-centre", layout, overhead_centre, centre, 155, 64),
        camera("over-district-boundary", layout, district_view, district, 92, 72),
        camera("over-fringe", layout, fringe_view, fringe, 112, 53),
        road_view("downtown-arterial", layout, arterial),
        road_view("residential-street", layout, local),
        camera("junction", layout, spot, node, 0.1, 4, marker),
    ]


if __name__ == "__main__":
    raw, save = map(Path, sys.argv[1:])
    plan = json.loads(raw.read_text())["plan"]
    print("\n".join(cameras(plan, Layout(save / "modern-cities-layout.dat"))))
