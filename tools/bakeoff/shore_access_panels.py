"""Compare shoreline consolidation against the Task 21 bridge-heavy previews."""
import argparse
from html import escape
import json
from pathlib import Path

import matplotlib.pyplot as plt
from matplotlib.patches import Patch
import numpy as np
import shapely as geo
from shapely.geometry import LineString, box, shape

from relief_panels import INK, PAPER, dimensions, map_panel, read
from waterworks import building_square, polygons
from waterworks_panels import measure

NATURAL = "#2a7151"
PARK = "#9dbb59"
RESTORED = "#edbb66"
SUBMERGED = "#b45e6a"


def panel(out, name, title, bounds, exports, overlays):
    fig, axes = plt.subplots(1, 2, figsize=(10, 5.5), facecolor=PAPER)
    x0, x1, z0, z1 = bounds
    frame = box(x0, z0, x1, z1)
    for index, (ax, export) in enumerate(zip(axes, exports)):
        extent, step, grid, streets, checks = export
        visible = [row for row, bounds in streets if frame.intersects(bounds)]
        whole = name in ("city", "boundary")
        map_panel(ax, (extent, step, grid, visible, checks), (x0, x1, z0, z1), whole=whole)
        ax.set_title(("Task 21", "Task 22")[index], color=INK, fontsize=11)
        if index:
            xx, zz = np.meshgrid(np.linspace(x0, x1, 600), np.linspace(z0, z1, 600))
            for geometry, color in overlays:
                mask = geo.intersects_xy(geometry, xx, zz)
                if mask.any():
                    ax.contourf(xx, zz, mask, levels=[.5, 1.5], colors=[color], alpha=.52, zorder=1.5)
    fig.suptitle(title, color=INK, fontsize=14)
    fig.subplots_adjust(.04, .08, .96, .86, .065)
    fig.legend(handles=[Patch(color=color, label=label) for color, label in [
        (NATURAL, "Natural land"), (PARK, "Park"), (RESTORED, "Restored dry bank"), (SUBMERGED, "Absorbed islet")
    ]], loc="lower center", ncols=4, frameon=False, fontsize=9)
    fig.savefig(out / f"{name}.jpg", dpi=115, pil_kwargs={"quality": 86})
    plt.close(fig)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("site", "old", "after", "previous_works", "works", "output"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--audit-only", action="store_true")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    site, previous, works = [json.loads(p.read_text()) for p in (args.site, args.previous_works, args.works)]
    access = json.loads(args.works.with_suffix(".audit.json").read_text())
    old, after = read(args.old), read(args.after)
    overlays = [(shape(item), color) for item, color in [
        (works["natural"], NATURAL), (works["park"], PARK),
        (access["restored"], RESTORED), (access["submerged"], SUBMERGED)
    ]]
    for geometry, _ in overlays:
        geo.prepare(geometry)
    views = [
        ("city", "Relief, street access and natural land", dimensions(0, 0, 4300, 4300)),
        ("boundary", "Boundary water and natural land", dimensions(0, 0, 4240, 4240))
    ]
    if site["seed"] == 4396:
        old_wall = max(old[-1]["exactColumns"]["retainingWalls"], key=lambda row: row["crest"]-row["terrain"],
                       default={"x": 1249, "z": -901})
        views += [
            ("weir", "East reach · 6 m weir", dimensions(930, -248, 220, 160)),
            ("pool", "Northern pool", dimensions(old_wall["x"], old_wall["z"], 240, 200))
        ]
    mids = [np.mean(b["span"], axis=0) for b in site["bridge_sites"]]
    for bridge, (x, z) in zip(site["bridge_sites"], mids):
        views.append((bridge["id"], bridge["id"].replace("-", " ").title(), dimensions(x, z, 510, 510)))
    former = [LineString(b["coordinates"]).interpolate(.5, normalized=True)
              for b in previous["roads"] if "bridge" in b]
    former_tree = geo.STRtree(former)
    changes = geo.union_all([overlays[i][0] for i in (0, 2, 3)])
    geo.prepare(changes)
    for x in range(-4, 5):
        for z in range(-4, 5):
            bounds = dimensions(x*450, z*450, 510, 510)
            x0, x1, z0, z1 = bounds
            tile = box(x0+30, z0+30, x1-30, z1-30)
            removed = len(former_tree.query(tile, predicate="intersects"))
            if removed or changes.intersects(tile):
                views.append((f"access-{x}_{z}", f"({x*450}, {z*450}) · {removed} former crossings", bounds))
    exports = [
        (extent, step, grid, [(row, box(*LineString(row["path"]).bounds)) for row in roads], checks)
        for extent, step, grid, roads, checks in (old, after)
    ]
    if not args.audit_only:
        for name, title, bounds in views:
            panel(args.output, name, title, bounds, exports, overlays)

    natural = list(polygons(overlays[0][0]))
    audit = access["checks"] | measure(old, after, works, distinguish_shore=True)
    dry = shape(site["water"]).union(shape(site["land"])).difference(shape(works["water"]))
    eligible = dry.difference(overlays[0][0]).difference(overlays[1][0])
    paths = [LineString(row["path"]) for row in after[3]]
    covered = geo.union_all(geo.buffer(paths, 100, quad_segs=8))
    audit["coverageExported"] = covered.intersection(eligible).area / eligible.area
    audit["naturalBuildable"] = sum(building_square(p) is not None for p in natural)
    audit["naturalSubBlock"] = len(natural) - audit["naturalBuildable"]
    audit["minimumBridgeSpacing"] = min(float(np.linalg.norm(a-b)) for i, a in enumerate(mids) for b in mids[i+1:])
    (args.output / "access.json").write_text(json.dumps(audit, indent=2))
    (args.output / "checks.json").write_text(json.dumps(after[-1], indent=2))
    (args.output / "panels.html").write_text(
        '<!doctype html><meta charset="utf-8"><style>body{background:#f8f4e8;color:#322e29;'
        'font:16px system-ui;max-width:1100px;margin:2rem auto}img{width:100%}</style>'
        f'<h1>Seed {site["seed"]}</h1><p><a href="../index.html">Task 22</a> · '
        '<a href="checks.json">Exact physical checks</a> · <a href="access.json">Access audit</a></p>'
        + ''.join(f'<figure><img loading="lazy" src="{name}.jpg" alt="{escape(title)}">'
                  f'<figcaption>{escape(title)}</figcaption></figure>' for name, title, _ in views))


if __name__ == "__main__":
    main()
