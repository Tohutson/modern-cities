"""Turn sampled plans into review images, measurements and a Markdown appendix."""
import csv
from collections import Counter, defaultdict
import json
import math
from pathlib import Path
import statistics

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[2]
EVIDENCE = ROOT / "evidence/task8"
SEEDS = (12345, 2026, 42, 314159265, -2718281828)
RADII = (192, 448, 1000, 2000)
WIDTHS = {"ARTERIAL": 13, "COLLECTOR": 8, "LOCAL": 5}
DISTRICTS = ("CENTRE", "COMMERCIAL", "RESIDENTIAL", "PARK")
COLORS = ("#eee8da", "#dbc798", "#c69862", "#a56948", "#773d34")


def point(record):
    return record["x"], record["z"]


def convex_hull(points):
    ordered = sorted(set(points))

    def side(vertices):
        hull = []
        for x, z in vertices:
            while len(hull) >= 2:
                (ax, az), (bx, bz) = hull[-2:]
                if (bx - ax) * (z - az) > (bz - az) * (x - ax):
                    break
                hull.pop()
            hull.append((x, z))
        return hull[:-1]

    return side(ordered) + side(reversed(ordered))


def block_dimensions(boundary):
    points = [point(vertex) for vertex in boundary]
    edges = list(zip(points, points[1:] + points[:1]))
    area = abs(sum(ax * bz - az * bx for (ax, az), (bx, bz) in edges)) / 2
    hull = convex_hull(points)
    rectangles = []
    for (ax, az), (bx, bz) in zip(hull, hull[1:] + hull[:1]):
        dx, dz = bx - ax, bz - az
        length = math.hypot(dx, dz)
        along = [(x * dx + z * dz) / length for x, z in hull]
        across = [(z * dx - x * dz) / length for x, z in hull]
        short, long = sorted((max(along) - min(along), max(across) - min(across)))
        rectangles.append((short * long, short, long))
    _, short, long = min(rectangles)
    return area, short, long


def measure(plan):
    lengths = Counter()
    degree = Counter()
    distances = []
    bridges = Counter()
    orientation = defaultdict(Counter)
    sx, sz = point(plan["site"])
    radius = plan["site"]["radius"]
    for street in plan["streets"]:
        start, end = point(street["start"]), point(street["end"])
        street_class = street["streetClass"]
        lengths[street_class] += math.dist(start, end)
        bridges[street_class] += len(street["bridges"])
        degree.update((start, end))
        dx, dz = end[0] - start[0], end[1] - start[1]
        orientation[street_class][round(math.degrees(math.atan2(dz, dx)) % 90 / 5) * 5 % 90] += math.hypot(dx, dz)
    for (x, z), connections in degree.items():
        if connections == 1:
            distances.append(math.hypot(x - sx, z - sz) / radius)
    by_district = defaultdict(list)
    for block in plan["blocks"]:
        by_district[block["district"]].append(block_dimensions(block["boundary"]))
    return {
        "lengths_m": dict(lengths),
        "bridge_intervals": dict(bridges),
        "junctions": sum(connections >= 3 for connections in degree.values()),
        "dead_ends": len(distances),
        "interior_dead_ends": sum(distance < 0.94 for distance in distances),
        "angle_length_m": dict(orientation),
        "districts": {
            district: dict(zip(("area_m2", "short_m", "long_m"), map(statistics.median, zip(*values))))
            | {"count": len(values)}
            for district, values in by_district.items()
        },
    }


def proposed_centre(radius):
    return 20 + 180 / (1 + math.exp(-(radius - 900) / 350))


def proposed_height(radius, fraction):
    return 12 + (proposed_centre(radius) - 12) * (1 - (3 * fraction**2 - 2 * fraction**3))


def font(size):
    return ImageFont.load_default(size=size)


def render(seed, radius, source, row, destination):
    if source.is_file():
        with Image.open(source) as original:
            image = Image.new("RGB", (original.width + 278, original.height), "#f6f2e9")
            image.paste(original, (0, 0))
            x = original.width + 22
    else:
        image = Image.new("RGB", (1378, 790), "#f6f2e9")
        draw = ImageDraw.Draw(image)
        draw.text((48, 60), f"Seed {seed}  /  radius {radius} m", fill="#232e2a", font=font(32))
        draw.text((48, 126), row["failure"], fill="#643c32", font=font(22))
        x = 1122
    draw = ImageDraw.Draw(image)
    draw.text((x, 42), "Proposed height cap", fill="#232e2a", font=font(24))
    draw.text((x, 80), "Height above street grade", fill="#44554d", font=font(16))
    draw.text((x, 105), "Illustrative. No buildings.", fill="#44554d", font=font(16))
    center_x, center_y, extent = x + 115, 244, 99
    for index, color in enumerate(COLORS):
        width = round(extent * (1 - index / 5))
        draw.ellipse((center_x - width, center_y - width, center_x + width, center_y + width),
                     fill=color, outline="#f6f2e9", width=2)
    for index, label in enumerate(("Centre", "Halfway", "City edge")):
        y = 375 + 42 * index
        draw.rounded_rectangle((x, y, x + 24, y + 24), radius=3, fill=COLORS[(4, 2, 0)[index]])
        draw.text((x + 35, y + 1), f"{label}  {proposed_height(radius, index / 2):.0f} m",
                  fill="#232e2a", font=font(18))
    if source.is_file():
        fringe = min(78, radius * 0.38)
        # Coordinates and extent of the production PlanImage map, excluding its legend.
        centre_x, centre_y = 462, 497
        extent = radius + row["site"]["blendWidth"] + max(64, radius // 5)
        pixels = (radius - fringe) * 432 / extent
        bounds = (centre_x - pixels, centre_y - pixels, centre_x + pixels, centre_y + pixels)
        for angle in range(0, 360, 4):
            draw.arc(bounds, angle, angle + 2, fill="#8a642f", width=2)
        draw.line((x, 547, x + 26, 547), fill="#8a642f", width=2)
        draw.text((x + 35, 536), "Inner fringe boundary", fill="#232e2a", font=font(17))
        draw.text((x, 566), f"Outer {fringe:.0f} m inside city edge", fill="#44554d", font=font(16))
        draw.text((x, 630), "Widths with sidewalks", fill="#232e2a", font=font(19))
        for index, (road, width) in enumerate(WIDTHS.items()):
            draw.text((x, 664 + index * 27), f"{road.title()}  {width + 4} m",
                      fill="#44554d", font=font(16))
    image.save(destination)


def evidence_for(seed, radius):
    group = "base" if radius <= 448 else "large"
    run = f"task8-{seed}-{group}"
    folder = ROOT / "evidence/city-preview" / run
    raw = folder / f"scale-{radius}.json"
    source = folder / f"seed-{seed}-radius-{radius}.png"
    output = {"seed": seed, "radius_m": radius, "proposed_centre_cap_m": proposed_centre(radius)}
    if raw.is_file():
        entry = json.loads(raw.read_text())
        output["timing_s"] = entry["timing"]
        output["rejected"] = entry["rejected"]
        output["widenings"] = entry["widenings"]
        if "plan" in entry:
            output.update(measure(entry["plan"]))
            site = entry["plan"]["site"]
            output["site"] = {name: site[name] for name in ("x", "z", "landFraction", "blendWidth")}
            output["vanilla_outlet"] = entry["plan"]["water"]["joinsVanilla"]
        else:
            output["failure"] = "No site met the configured land and blend rules."
    if not source.is_file() and "failure" not in output:
        log = EVIDENCE / f"{run}.log"
        lines = log.read_text().splitlines() if log.is_file() else []
        error = next((line.split("] ")[-1] for line in lines if f"Radius {radius} failed:" in line), None)
        fatal = next((line.strip() for line in lines if "OutOfMemoryError" in line), None)
        finished = (folder / "exit-status.txt").is_file()
        if not (error or fatal or finished):
            return None
        output["failure"] = error or fatal or "The process exited without writing this preview."
    name = f"seed-{seed}-radius-{radius}.png"
    render(seed, radius, source, output, EVIDENCE / "previews" / name)
    return output


def appendix(rows):
    lines = [
        "| Seed | Radius m | Centre cap m | Plan total s | Graph s | Arterial km | Collector km | Local km | Bridge intervals | Junctions | Ends (interior) |",
        "|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in rows:
        fields = [row["seed"], row["radius_m"], round(row["proposed_centre_cap_m"])]
        timing = row.get("timing_s", {})
        fields.extend(f"{timing[key]:.2f}" if key in timing else "—" for key in ("total", "plan"))
        if "lengths_m" in row:
            fields.extend(f'{row["lengths_m"].get(road, 0) / 1000:.2f}' for road in WIDTHS)
            fields.extend((sum(row["bridge_intervals"].values()), row["junctions"],
                           f'{row["dead_ends"]} ({row["interior_dead_ends"]})'))
        else:
            fields.extend(["—"] * 6)
        lines.append("| " + " | ".join(map(str, fields)) + " |")
    lines.extend(("", "| Seed | Radius m | Centre | Commercial | Residential | Park |",
                  "|---:|---:|---|---|---|---|"))
    for row in rows:
        fields = [row["seed"], row["radius_m"]]
        for district in DISTRICTS:
            block = row.get("districts", {}).get(district)
            fields.append(f'{block["count"]} · {block["short_m"]:.0f}×{block["long_m"]:.0f} m · '
                          f'{block["area_m2"]:,.0f} m²' if block is not None else "—")
        lines.append("| " + " | ".join(map(str, fields)) + " |")
    return "\n".join(lines) + "\n"


def main():
    previews = EVIDENCE / "previews"
    previews.mkdir(parents=True, exist_ok=True)
    rows = [row for seed in SEEDS for radius in RADII if (row := evidence_for(seed, radius))]
    (EVIDENCE / "numbers.json").write_text(json.dumps({"nominal_widths_m": {
        road: {"carriageway": width, "right_of_way_with_sidewalks": width + 4}
        for road, width in WIDTHS.items()}, "samples": rows}, indent=2) + "\n")
    with (EVIDENCE / "numbers.csv").open("w", newline="") as output:
        columns = ["seed", "radius_m", "proposed_centre_cap_m", "total_s", "site_s", "graph_s", "exactSurvey_s",
                   "layout_s", "arterial_m", "collector_m", "local_m", "bridge_intervals", "junctions",
                   "dead_ends", "interior_dead_ends", "failure"]
        writer = csv.DictWriter(output, fieldnames=columns)
        writer.writeheader()
        for row in rows:
            summary = {key: row[key] for key in columns if key in row}
            if "timing_s" in row:
                summary.update({f"{key if key != 'plan' else 'graph'}_s": value
                                for key, value in row["timing_s"].items()})
            if "lengths_m" in row:
                summary.update({f"{road.lower()}_m": row["lengths_m"].get(road, 0) for road in WIDTHS})
                summary["bridge_intervals"] = sum(row["bridge_intervals"].values())
            writer.writerow(summary)
    (EVIDENCE / "tables.md").write_text(appendix(rows))
    completed = {(row["seed"], row["radius_m"]) for row in rows}
    for seed in SEEDS:
        sheet = Image.new("RGB", (1520, 1080), "#e9e7e0")
        for index, radius in enumerate(RADII):
            path = previews / f"seed-{seed}-radius-{radius}.png"
            if (seed, radius) in completed:
                with Image.open(path) as image:
                    image.thumbnail((748, 528), Image.Resampling.LANCZOS)
                    sheet.paste(image, (6 + (index % 2) * 760, 6 + (index // 2) * 540))
        sheet.save(previews / f"seed-{seed}-overview.png")


if __name__ == "__main__":
    main()
