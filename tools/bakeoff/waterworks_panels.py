"""Render paired waterworks details and audit the exported street geometry."""
import argparse
from collections import defaultdict
from html import escape
import json
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.collections import LineCollection
from matplotlib.patches import Circle
import numpy as np
import shapely as geo
from shapely.geometry import LineString, Point, shape

from relief_panels import INK, PAPER, dimensions, map_panel, read


def boundary(geometry):
    return [list(line.coords) for line in geo.get_parts(geometry.boundary)]


def measure(old, after, aqua, distinguish_shore=False):
    water = shape(aqua["water"])
    connections = defaultdict(set)
    paths = []
    wet_roads = []
    shore_roads = []
    shore = water.boundary if distinguish_shore else None
    geo.prepare(water)
    for row in after[3]:
        profile = row["profile"]
        first, last = profile["from"], profile["to"]
        connections[first].add(last)
        connections[last].add(first)
        path = LineString(row["path"])
        paths.append(path)
        if not profile["bridges"] and water.intersects(path):
            crossing = path.intersection(water)
            if shore is not None and crossing.length > .05:
                contact = crossing.intersection(shore)
                if contact.length > .05:
                    near = contact.representative_point()
                    shore_roads.append({"x": near.x, "z": near.y, "length": contact.length})
                crossing = crossing.difference(shore)
            if crossing.length > .05:
                near = crossing.representative_point()
                wet_roads.append({"x": near.x, "z": near.y, "length": crossing.length})
    remaining = set(connections)
    sizes = []
    while remaining:
        todo = [remaining.pop()]
        size = 0
        while todo:
            at = todo.pop()
            size += 1
            for other in connections[at] & remaining:
                remaining.remove(other)
                todo.append(other)
        sizes.append(size)
    old_paths = [LineString(x["path"]) for x in old[3]]
    movement = geo.union_all(old_paths).difference(geo.union_all(paths).buffer(.002)).length
    result = dict(components=sorted(sizes, reverse=True), unexpectedWater=wet_roads,
                  oldCentrelineMissingMetres=round(movement, 5))
    if distinguish_shore:
        result["shoreBoundaryContacts"] = shore_roads
    return result


def paired(out, name, title, bounds, exports, old_water, aqua, features):
    fig, axes = plt.subplots(1, 2, figsize=(10, 5.5), facecolor=PAPER)
    new_water = shape(aqua["water"])
    new_boundary, old_boundary = boundary(new_water), boundary(old_water)
    differences = new_water.symmetric_difference(old_water)
    added_bridges = [entry["coordinates"] for entry in aqua["roads"] if "bridge" in entry]
    reached = aqua["access"]["newLand"]
    missed = aqua["access"]["unserved"]
    for i, ax in enumerate(axes):
        extent, step, grid, streets, checks = exports[i]
        x0, x1, z0, z1 = bounds
        visible = []
        for street in streets:
            path = street["path"]
            lo_x, lo_z = np.min(path, axis=0)
            hi_x, hi_z = np.max(path, axis=0)
            if lo_x <= x1 and lo_z <= z1 and hi_x >= x0 and hi_z >= z0:
                visible.append(street)
        map_panel(ax, (extent, step, grid, visible, checks), bounds, whole=name in ("city", "boundary"))
        ax.set_title(("Task 20", "Task 21")[i], color=INK, fontsize=10)
        if i == 1 and name in ("city", "boundary"):
            for rows, color, marker in [(reached, "#134b36", "."), (missed, "#aa2b59", "+")]:
                ax.scatter([r["x"] for r in rows], [r["z"] for r in rows], s=12,
                           color=color, marker=marker, alpha=.7)
        if name == "boundary":
            # Highlight changed shore columns around the inner city boundary.
            for poly in geo.get_parts(differences):
                p = poly.representative_point()
                if p.distance(Point(0, 0)) > 1989:
                    ax.plot(p.x, p.y, ".", ms=1.4, c="#972e61")
        if name in ("weir", "north-bridge", "pool") or name.startswith("access"):
            ax.add_collection(LineCollection(new_boundary if i else old_boundary, colors="#176777", linewidths=.55))
        if i == 1:
            ax.add_collection(LineCollection(added_bridges, colors="#5e143a", linewidths=1.1))
        if name == "weir" and i == 1:
            weir = shape(aqua["weir"])
            ax.add_collection(LineCollection(boundary(weir), colors="#7f3346", linewidths=2))
            ax.text(941, -248, "68 m", color=INK, fontsize=8,
                    bbox={"facecolor": PAPER, "edgecolor": "none", "pad": 2})
            ax.text(900, -242, "62 m", color=INK, fontsize=8,
                    bbox={"facecolor": PAPER, "edgecolor": "none", "pad": 2})
        if i == 1 and name.startswith("access"):
            for item in features:
                m = LineString(item["coordinates"]).interpolate(.5, normalized=True)
                ax.add_patch(Circle((m.x, m.y), 7, facecolor="none", edgecolor="#5e143a", lw=.6))
    fig.suptitle(title, color=INK, fontsize=14)
    fig.subplots_adjust(.04, .04, .96, .86, .07)
    fig.savefig(out / f"{name}.jpg", dpi=145, pil_kwargs={"quality": 90})
    plt.close(fig)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("site", "old", "after", "works", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    site = json.loads(args.site.read_text())
    aqua = json.loads(args.works.read_text())
    exports = read(args.old), read(args.after)
    bridges = [row for row in aqua["roads"] if "bridge" in row]
    views = [
        ("city", "Relief and street access", dimensions(0, 0, 4300, 4300), []),
        ("boundary", "Changed boundary water in purple", dimensions(0, 0, 4240, 4240), []),
    ]
    if site["seed"] == 4396:
        north = next(bridge for bridge in site["bridge_sites"] if bridge["id"] == "north-bridge")
        x, z = np.mean(north["span"], axis=0)
        old_wall = max(exports[0][-1]["exactColumns"]["retainingWalls"], key=lambda row: row["crest"] - row["terrain"])
        views += [
            ("weir", "East reach · solid weir at x 930", dimensions(930, -248, 220, 160), []),
            ("north-bridge", "North bridge and approaches", dimensions(x, z, 360, 275), []),
            ("pool", "Northern pool and former tall retaining crest",
             dimensions(old_wall["x"], old_wall["z"], 240, 200), []),
        ]
    tiles = defaultdict(list)
    for item in bridges:
        mid = LineString(item["coordinates"]).interpolate(.5, normalized=True)
        tiles[round(mid.x / 450), round(mid.y / 450)].append(item)
    for (x, z), entries in sorted(tiles.items()):
        views.append((f"access-{x}_{z}", f"Access at ({x*450}, {z*450}) · {len(entries)} bridges",
                      dimensions(x*450, z*450, 510, 510), entries))
    old_water = shape(site["water"])
    for name, title, bounds, items in views:
        paired(args.output, name, title, bounds, exports, old_water, aqua, items)
    audit = measure(exports[0], exports[1], aqua)
    (args.output / "checks.json").write_text(json.dumps(exports[1][-1], indent=2))
    (args.output / "access.json").write_text(json.dumps(aqua["access"] | audit | {"bridges": bridges}, indent=2))
    spans = exports[1][-1]["checks"]["bridges"]
    with (args.output / "bridges.txt").open("w") as out:
        for row in spans:
            out.write(f'{row["id"]} at ({row["x"]:.1f}, {row["z"]:.1f}) · '
                      f'{row["minimumClearance"]:g}–{row["maximumClearance"]:g} m clearance\n')
    (args.output / "panels.html").write_text(
        '<!doctype html><meta charset="utf-8"><style>body{background:#f8f4e8;color:#322e29;'
        'font:16px system-ui;max-width:1100px;margin:2rem auto}img{width:100%}</style>'
        f'<h1>Seed {site["seed"]}</h1><p><a href="checks.json">Physical checks</a> · '
        '<a href="access.json">Access audit and unserved parcels</a> · <a href="bridges.txt">Bridge clearances</a></p>'
        + ''.join(f'<figure><img src="{name}.jpg" alt="{escape(title)}"><figcaption>{escape(title)}</figcaption></figure>'
                  for name, title, _, _ in views))


if __name__ == "__main__":
    main()
