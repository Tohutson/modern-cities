"""Render paired designed-relief previews at the same framing and height scale."""
import argparse
import json
import struct
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
from matplotlib.collections import LineCollection
from matplotlib.colors import LightSource, LinearSegmentedColormap, Normalize
from matplotlib.lines import Line2D

COLORS = {"ARTERIAL": "#562f29", "COLLECTOR": "#aa663e", "LOCAL": "#fdf7e9"}
WIDTHS = {"ARTERIAL": 1.08, "COLLECTOR": .78, "LOCAL": .56}
HEIGHT = LinearSegmentedColormap.from_list("ground", [
    "#56755e", "#779b6e", "#c2c18a", "#d5b693", "#ad8a72", "#ebd2ac"
])
WATER = "#608f9e"
INK = "#322e29"
PAPER = "#f8f4e8"


def read(directory):
    with (directory / "surface.bin").open("rb") as data:
        extent, width, step = struct.unpack(">iii", data.read(12))
        cells = np.fromfile(data, dtype=np.dtype([
            ("target", ">f4"), ("surface", ">f4"), ("water", ">f4"), ("zone", "i1")
        ])).reshape(width, width)
    return (extent, step, cells, json.loads((directory / "streets.json").read_text()),
            json.loads((directory / "checks.json").read_text()))


def profile_path(road, first, last):
    path = np.asarray(road["path"])
    dist = np.r_[0, np.cumsum(np.linalg.norm(np.diff(path, axis=0), axis=1))]
    at = np.r_[first, dist[(first < dist) & (dist < last)], last]
    return np.c_[np.interp(at, dist, path[:, 0]), np.interp(at, dist, path[:, 1])]


def dimensions(x, z, width, height):
    return x - width / 2, x + width / 2, z - height / 2, z + height / 2


def map_panel(ax, export, bounds, whole=False, annotate=None):
    extent, step, raster, streets, checks = export
    axis = np.arange(-extent, extent + 1, step)
    x0, x1, z0, z1 = bounds
    ix = np.flatnonzero((axis >= x0 - 2*step) & (axis <= x1 + 2*step))
    iz = np.flatnonzero((axis >= z0 - 2*step) & (axis <= z1 + 2*step))
    cells = raster[np.ix_(iz, ix)]
    land = cells["surface"].astype(float)
    dx, dz = np.meshgrid(axis[ix], axis[iz])
    angle = np.arctan2(dz, dx)
    radius = checks["radius"]
    widths = checks["ringWidths"]
    sectors = np.linspace(0, np.pi*2, len(widths)+1)
    outer = radius + np.interp(angle % (np.pi*2), sectors, widths + widths[:1])
    beyond = np.hypot(dx, dz) > outer + 16
    sea = np.isfinite(cells["water"])
    shade = LightSource(azdeg=320, altdeg=44).shade(land, HEIGHT, norm=Normalize(54, 118),
                                                  vert_exag=2.1, dx=step, dy=-step,
                                                  blend_mode="soft")
    shade[sea, :3] = matplotlib.colors.to_rgb(WATER)
    shade[beyond, :3] = matplotlib.colors.to_rgb(PAPER)
    ax.imshow(shade, extent=(axis[ix[0]]-step/2, axis[ix[-1]]+step/2,
                            axis[iz[-1]]+step/2, axis[iz[0]]-step/2), interpolation="bilinear")
    ax.contour(axis[ix], axis[iz], np.ma.masked_where(sea | beyond, land),
               levels=np.arange(48, 145, 8 if whole else 4), colors=INK,
               linewidths=.33 if whole else .45, alpha=.45)
    angles = np.linspace(0, np.pi*2, 769)
    edge = radius + np.interp(angles, sectors, widths + widths[:1])
    for rad, style in [(radius, "--"), (edge - checks["nativeRimDepth"], ":"), (edge, "-")]:
        ax.plot(rad*np.cos(angles), rad*np.sin(angles), color=INK, alpha=.44, lw=.65, ls=style)
    for road_class in ("LOCAL", "COLLECTOR", "ARTERIAL"):
        paths = [r["path"] for r in streets if r["profile"]["roadClass"] == road_class]
        ax.add_collection(LineCollection(paths, colors=COLORS[road_class],
                                         linewidths=WIDTHS[road_class] * (1 if whole else 1.32)))
    for road in streets:
        profile = road["profile"]
        length = profile["points"][-1]["distance"]
        spans = [profile_path(road, a*length, b*length) for a, b in profile["bridges"]]
        if spans:
            ax.add_collection(LineCollection(spans, colors="#813f37", linewidths=1.85))
    inside = [c for c in checks["groundConflicts"] if x0 <= c["x"] <= x1 and z0 <= c["z"] <= z1]
    if inside:
        ax.scatter([c["x"] for c in inside], [c["z"] for c in inside], s=9, marker="x", c="#ad1947")
    if annotate in ("blend", "water", "banks"):
        exact = checks.get("exactColumns", {})
        if annotate == "blend":
            markers = checks.get("wetRimMismatches", [])
        elif annotate == "water":
            markers = exact.get("waterConflicts", checks.get("waterSeams", []))
        else:
            markers = exact.get("retainingWalls", [
                c for c in checks["groundConflicts"] if c["rule"] == "bank vs frontage"
            ])
        visible = [m for m in markers if x0 <= m["x"] <= x1 and z0 <= m["z"] <= z1]
        if visible:
            ax.scatter([m["x"] for m in visible], [m["z"] for m in visible],
                       s=9, marker="+", c="#7a245c", alpha=.73)
    if annotate == "deviation" and "hotspot" in checks:
        point = checks["hotspot"]
        ax.scatter([point["x"]], [point["z"]], s=65, marker="+", c="#7a245c")
        ax.annotate(f'{point["deviation"]:.1f} m', (point["x"], point["z"]),
                    xytext=(8, 8), textcoords="offset points", color="#7a245c",
                    bbox=dict(facecolor=PAPER, edgecolor="none", pad=2))
    if annotate == "junction":
        nearby = {}
        for r in streets:
            points = r["profile"]["points"]
            for p in (points[0], points[-1]):
                key = (p["x"], p["z"])
                if x0+20 < key[0] < x1-20 and z0+20 < key[1] < z1-20:
                    nearby[key] = nearby.get(key, [0, p["halfHeight"]/2])
                    nearby[key][0] += 1
        for (x, z), (degree, level) in nearby.items():
            if degree >= 3:
                ax.annotate(f"{level:g}", (x, z), textcoords="offset points", xytext=(3, 4),
                            fontsize=7, color=INK,
                            bbox=dict(boxstyle="round,pad=.18", fc=PAPER, ec="none", alpha=.90))
    length = 500 if whole else (100 if x1-x0 >= 460 else 50)
    bx, bz = x0 + .06*(x1-x0), z1 - .067*(z1-z0)
    ax.plot([bx, bx+length], [bz, bz], color=INK, lw=1.25)
    ax.text(bx, bz-.02*(z1-z0), f"{length} m", color=INK, fontsize=8,
            bbox=dict(facecolor=PAPER, edgecolor="none", pad=1))
    ax.set(xlim=(x0, x1), ylim=(z1, z0), aspect="equal")
    ax.set_axis_off()


def map_pair(out, name, description, exports, bounds, whole=False, annotate=None):
    fig, axs = plt.subplots(1, 2, figsize=(13, 7 if whole else 5.8), facecolor=PAPER)
    fig.suptitle(description, fontsize=16, color=INK, fontweight="bold")
    for ax, export in zip(axs, exports):
        map_panel(ax, export, bounds, whole, annotate)
        ax.set_title(export[-1].get("label", export[-1]["setting"].capitalize()), fontsize=11, color=INK)
    if whole:
        bars = [Line2D([0], [0], color=c, lw=2, label=k.title()) for k, c in COLORS.items()]
        bars += [Line2D([0], [0], color=WATER, lw=3, label="Water"),
                 Line2D([0], [0], color="#ad1947", marker="x", lw=0, label="Conflict")]
        fig.legend(handles=bars, loc="lower left", bbox_to_anchor=(.05, .022), ncol=5,
                   frameon=False, labelcolor=INK, fontsize=9)
        scalar = plt.cm.ScalarMappable(norm=Normalize(54, 118), cmap=HEIGHT)
        cax = fig.add_axes((.59, .057, .34, .017))
        fig.colorbar(scalar, cax=cax, orientation="horizontal", label="Height (blocks)")
    fig.subplots_adjust(top=.89 if whole else .86, bottom=.12 if whole else .05, left=.04, right=.96, wspace=.07)
    fig.savefig(out / f"{name}.jpg", dpi=155, pil_kwargs={"quality": 92})
    plt.close(fig)


def longest_arterial(streets):
    import heapq
    roads = [r["profile"] for r in streets if r["profile"]["roadClass"] == "ARTERIAL"]
    neighbours = {}
    for i, p in enumerate(roads):
        distance = p["points"][-1]["distance"]
        neighbours.setdefault(p["from"], []).append((p["to"], distance, i, False))
        neighbours.setdefault(p["to"], []).append((p["from"], distance, i, True))
    routes = []
    for start in sorted(neighbours):
        reached, via = {start: 0}, {}
        queue = [(0, start)]
        while queue:
            distance, node = heapq.heappop(queue)
            if distance != reached[node]:
                continue
            for end, length, edge, reverse in neighbours[node]:
                if distance+length < reached.get(end, float("inf")):
                    reached[end] = distance+length
                    via[end] = node, edge, reverse
                    heapq.heappush(queue, (reached[end], end))
        end = max(reached, key=reached.get)
        route, current = [], end
        while current != start:
            current, edge, reverse = via[current]
            route.append((edge, reverse))
        if route:
            routes.append((reached[end], list(reversed(route))))
    unique = []
    for distance, route in sorted(routes, key=lambda r: -r[0]):
        edge_ids = {e for e, _ in route}
        if all(len(edge_ids & prior)/len(edge_ids) < .50 for prior in unique):
            unique.append(edge_ids)
            yield [(roads[e]["from"], roads[e]["to"], reverse) for e, reverse in route]
        if len(unique) == 3:
            return


def steepest(exports):
    def grade(p):
        xyz = p["points"]
        return max(abs(a["halfHeight"] - b["halfHeight"])/2/(b["distance"]-a["distance"])
                   for a, b in zip(xyz, xyz[1:]))
    choices = {}
    for export in exports:
        roads = [r["profile"] for r in export[3] if r["profile"]["roadClass"] == "LOCAL"]
        for p in sorted(roads, key=grade, reverse=True)[:2]:
            choices.setdefault((p["from"], p["to"], False), None)
    return [[road] for road in choices]


def plots(out, exports, arterial_routes, local_routes):
    for title, choices in [("arterials", arterial_routes), ("locals", local_routes)]:
        fig, axs = plt.subplots(len(choices), 2, figsize=(13, 2.35*len(choices)+1.2),
                                squeeze=False, facecolor=PAPER)
        fig.suptitle("Long arterial routes" if title == "arterials" else "Steepest local streets in either run",
                     fontsize=16, fontweight="bold", color=INK)
        for col, export in enumerate(exports):
            index = {(r["profile"]["from"], r["profile"]["to"]): r["profile"] for r in export[3]}
            for row, route in enumerate(choices):
                ax = axs[row][col]
                offset = 0
                for start, finish, reverse in route:
                    p = index[start, finish]
                    pts = p["points"]
                    distances = [q["distance"] for q in pts]
                    length = distances[-1]
                    xx = [offset + (length - t if reverse else t) for t in distances]
                    ax.plot(xx, [q["target"] for q in pts], c="#797068", lw=1, alpha=.75, ls="--")
                    ax.plot(xx, [q["halfHeight"]/2 for q in pts], c="#782b28", lw=1.3)
                    for a, b in p["bridges"]:
                        lo, hi = ((1-b)*length, (1-a)*length) if reverse else (a*length, b*length)
                        ax.axvspan(offset+lo, offset+hi, color=WATER, alpha=.25, lw=0)
                    offset += length
                ax.set_xlim(0, offset)
                ax.set_facecolor("#fffdfa")
                ax.grid(color="#d8d3c6", alpha=.55, lw=.5)
                ax.spines[["right", "top"]].set_visible(False)
                ax.tick_params(labelsize=8)
                if row == 0:
                    ax.set_title(export[-1].get("label", export[-1]["setting"].capitalize()), fontsize=11)
                if col == 0:
                    ax.set_ylabel(f"{row+1} · height (m)", fontsize=9)
                if row == len(choices)-1:
                    ax.set_xlabel("Distance along street (m)", fontsize=9)
        for left, right in axs:
            a, b = left.get_ylim(), right.get_ylim()
            left.set_ylim(min(a[0], b[0]), max(a[1], b[1]))
            right.set_ylim(left.get_ylim())
        fig.legend(handles=[Line2D([0], [0], c="#797068", ls="--", label="Target"),
                            Line2D([0], [0], c="#782b28", label="Street"),
                            Line2D([0], [0], c=WATER, alpha=.45, lw=4, label="Bridge span")],
                   loc="lower center", ncol=3, frameon=False)
        fig.tight_layout(rect=(.02, .06, .99, .92))
        fig.savefig(out / f"{title}.jpg", dpi=155, pil_kwargs={"quality": 92})
        plt.close(fig)


def write_site(site_path, runs, out, compare=False):
    from shapely.geometry import shape
    site = json.loads(site_path.read_text())
    exports = [read(r) for r in runs]
    out.mkdir(parents=True, exist_ok=True)
    if compare:
        for export, label in zip(exports, ("Before · Task 19 gentle", "After · Task 20 gentle")):
            export[-1]["label"] = label
            if "exactColumns" in export[-1]:
                point = max(export[-1]["checks"]["districts"], key=lambda d: d["maxDeviation"])
                export[-1]["hotspot"] = {**point, "deviation": point["maxDeviation"]}
            else:
                point = max((p for r in export[3] for p in r["profile"]["points"]),
                            key=lambda p: abs(p["halfHeight"]/2 - p["target"]))
                export[-1]["hotspot"] = {**point, "deviation": abs(point["halfHeight"]/2 - point["target"])}
    size = 2 * exports[0][0] + 16
    bounds = dimensions(0, 0, size, size)
    map_pair(out, "city", "Designed relief · whole city", exports, bounds, True)
    core = next(d for d in site["districts"] if d["band"] == "dense")
    cx, cz = shape(core["area"]).representative_point().coords[0]
    map_pair(out, "blocks", "Core blocks", exports, dimensions(cx, cz, 590, 490), annotate="junction")
    from collections import Counter
    degrees = Counter((p["x"], p["z"]) for r in exports[0][3] for p in
                      (r["profile"]["points"][0], r["profile"]["points"][-1]))
    hub_x, hub_z = min((xy for xy in degrees if xy[1] < 0),
                      key=lambda xy: np.hypot(xy[0]-cx, xy[1]-cz) - 60*degrees[xy])
    map_pair(out, "junction", "Core junction and landings", exports, dimensions(hub_x, hub_z, 300, 240),
             annotate="junction")
    park = shape(site["parks"][0])
    map_pair(out, "park", "Park and surrounding streets", exports,
             dimensions(park.centroid.x, park.centroid.y, 950, 760))
    marker_source = exports[0 if compare else 1][-1]
    worst = max((c for c in marker_source["groundConflicts"] if "bank" not in c["rule"]),
                key=lambda c: c["actual"]-c["limit"], default=None)
    rx, rz = (worst["x"], worst["z"]) if worst else (0, -2050)
    map_pair(out, "ring", "Ground blend and native rim", exports, dimensions(rx, rz, 540, 450),
             annotate="blend" if compare else None)
    if compare:
        map_pair(out, "blend-checks", "All reported blend and mask locations", exports, bounds, True, "blend")
        map_pair(out, "water-checks", "Water-level discontinuities", exports, bounds, True, "water")
        for i, export in enumerate(exports):
            p = export[-1]["hotspot"]
            map_pair(out, f"deviation-{i + 1}", f'{("Former", "Current")[i]} maximum street deviation',
                     exports, dimensions(p["x"], p["z"], 570, 440), annotate="deviation")
        previous_banks = [c for c in exports[0][-1]["groundConflicts"] if "bank" in c["rule"]]
        if previous_banks:
            p = previous_banks[0]
            map_pair(out, "banks", "Former bank and frontage conflicts", exports,
                     dimensions(p["x"], p["z"], 480, 380), annotate="banks")
        old_seams = exports[0][-1].get("waterSeams", [])
        if old_seams:
            p = max(old_seams, key=lambda c: abs(c["designed"] - c["original"]))
            map_pair(out, "water-seam", "High river meets retained water", exports,
                     dimensions(p["x"], p["z"], 700, 560), annotate="water")
    for bridge in site["bridge_sites"]:
        (x1, z1), (x2, z2) = bridge["span"][0], bridge["span"][-1]
        map_pair(out, bridge["id"], bridge["id"].replace("-", " ").title(), exports,
                 dimensions((x1+x2)/2, (z1+z2)/2, 430, 360))
    plots(out, exports, list(longest_arterial(exports[0][3])), steepest(exports))
    return [e[-1] for e in exports]


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("site", type=Path)
    p.add_argument("gentle", type=Path)
    p.add_argument("hillier", type=Path)
    p.add_argument("output", type=Path)
    p.add_argument("--compare", action="store_true")
    args = p.parse_args()
    checks = write_site(args.site, [args.gentle, args.hillier], args.output, args.compare)
    (args.output / "checks.json").write_text(json.dumps(checks, indent=2)+"\n")


if __name__ == "__main__":
    main()
