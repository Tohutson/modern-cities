"""Render the framed-history preview sidecars with the existing bake-off scorecard."""
from csv import DictWriter
from html import escape
from pathlib import Path
import sys

from PIL import Image, ImageDraw
from shapely import union_all
from shapely.geometry import LineString, Point, box, shape
from shapely.strtree import STRtree

HERE = Path(__file__).resolve().parent
EVIDENCE = HERE.parent
sys.path.insert(0, str(EVIDENCE.parent / "tools/bakeoff"))
from model import Graph, Site, parts, read, write
from metrics import score
from render import View, Renderer, font
from report import score_table

REFERENCES = EVIDENCE / "task11"
REFERENCE_SCORES = EVIDENCE / "task14/references"
OLD = EVIDENCE / "city-world"
TASKS = ("4396-640", "4396-1000", "4396-2000", "wet-2000")
ERAS = {"dense": "#e6c09a", "prewar": "#ded0a3", "postwar": "#d9dcbc", "retail": "#d7b0a8"}
NAMES = {"dense": "Core", "prewar": "Pre-war", "postwar": "Post-war", "retail": "Strip"}
COMPARISONS = {"dense": "chicago", "prewar": "portland", "postwar": "irvine", "retail": "chicago"}
ROAD = {"local": ("#6c726e", 1), "collector": ("#526776", 2), "arterial": ("#314955", 3)}
INSPECTIONS = {
    "4396-640": "The bridge approaches and five-legged diagonal hub are easy to trace. The core and pre-war rows are sparse beside Chicago and Portland. The strip reads as one road, and the small parks sit back from the street. Abrupt road ends are prominent on both banks.",
    "4396-1000": "The radial hub and diagonal streets read together, and four straight crossings give the water shape. Some bridge approaches turn abruptly at the frame. The strip is legible, but the park has no street edge, the pre-war cells are underfilled, and the post-war crop has none of Irvine’s loops.",
    "4396-2000": "The hub and diagonal rows have the intended character. The strong core continuity score comes from long parallel runs; the Chicago crop makes the missing cross streets obvious. Both post-war loops close against an arterial, but they are isolated examples beside Irvine. The strip dies at the shore and most of the city remains empty.",
    "wet-2000": "The radial hub and straight inlet crossing are easy to read. Both are confined to a small eastern patch. The pre-war roads stop at pools, the strip has little frontage, and the isolated park lacks a street edge. There is no post-war loop to compare with Irvine.",
}


def street_map(site, graph, bounds, zoom, title, frame=(), natural=None, district=True):
    x0, y0, x1, y1 = bounds
    w, h = round((x1-x0)*zoom), round((y1-y0)*zoom)
    image = Image.new("RGB", (w, h + 43), "#fbf9f2")
    draw = ImageDraw.Draw(image)
    geo = box(*bounds)

    def pixels(seq):
        return [(round((x-x0)*zoom), round((y-y0)*zoom) + 43) for x, y in seq]

    def paint(geometry, color):
        for polygon in parts(geometry.intersection(geo), "Polygon"):
            # A mask preserves the underlying colour through islands and holes.
            mask = Image.new("1", (w, h + 43))
            painter = ImageDraw.Draw(mask)
            painter.polygon(pixels(polygon.exterior.coords), fill=1)
            for ring in polygon.interiors:
                painter.polygon(pixels(ring.coords), fill=0)
            image.paste(color, mask=mask)

    def path(geometry, color, width):
        for line in parts(geometry.intersection(geo), "LineString"):
            draw.line(pixels(line.coords), color, width * zoom, joint="curve")

    paint(site.land, "#eee9da")
    if district:
        for area, tag in site.districts.values():
            if tag in ERAS:
                paint(area, ERAS[tag])
    for park in site.parks:
        paint(park, "#8ca77b")
    if natural is not None:
        paint(natural, "#cad7c0")
    paint(site.water, "#a0c6d4")
    tree = STRtree([edge.line for edge in graph.edges])
    window = sorted(tree.query(geo))
    for cls, (color, width) in ROAD.items():
        for i in window:
            edge = graph.edges[i]
            if edge.road == cls:
                path(edge.line, color, width)
    for route in frame:
        if route["bridge"]:
            continue
        path(LineString(route["coordinates"]), "#9b4d34", 3 if route["class"] == "ARTERIAL" else 2)
    for i in window:
        for span in graph.edges[i].bridge_lines():
            path(span, "#724274", 5)
    draw.rectangle((0, 0, w, 42), fill="#fbf9f2")
    draw.text((13, 9), title, font=font(19, True), fill="#243943")
    draw.line((15, h+24, 15+50*zoom, h+24), fill="#293d45", width=3)
    draw.text((24+50*zoom, h+15), "50 m", fill="#293d45", font=font(14))
    return image


def read_site(path):
    data = read(path)
    data.setdefault("shores", [])
    data.setdefault("name", "Seeded city")
    for row in data["districts"]:
        row.setdefault("name", row["band"])
    return Site(data)


def prior(tag):
    if tag == "wet-2000":
        sys.path.insert(0, str(EVIDENCE / "task26"))
        from panels import load_site
        site, park, natural = load_site(2000, True)
        return site, Graph(read(EVIDENCE/"task26b/wet-final-plan/graph.json")), natural
    if tag == "4396-1000":
        return read_site(HERE/"work/seeded-1000.json"), Graph(read(HERE/"work/before-1000.json")), None
    variant = "indexed" if tag.endswith("2000") else "final"
    directory = OLD / f"task26b-{variant}-{tag}-forward"
    data = read(directory/"seeded-inputs.json")
    return read_site(directory/"seeded-inputs.json"), Graph(read(directory/"seeded-graph.json")), shape(data["natural"])


def window(x, y, span=350):
    half = span / 2
    return x-half, y-half, x+half, y+half


def focus(area, roads):
    pieces = list(parts(area, "Polygon"))
    centre = max(pieces, key=lambda g: g.area).representative_point()
    near = [r.line.interpolate(.5, normalized=True) for r in roads if area.covers(r.line.interpolate(.5, normalized=True))]
    return min(near, key=centre.distance) if near else centre


def montage(images):
    joined = Image.new("RGB", (sum(p.width for p in images), max(p.height for p in images)), "#fbf9f2")
    left = 0
    for image in images:
        joined.paste(image, (left, 0))
        left += image.width
    return joined


def save(image, path):
    image.save(path, quality=88, optimize=True)


def percent(value):
    return "—" if value is None else f"{value:.1%}"


def render(tag):
    paths = [HERE/"work"/f"{pass_name}-{tag}" for pass_name in ("first", "second")]
    if not (paths[0]/"checks.json").is_file():
        return None
    source = paths[0]
    raw = read(source/"site.json")
    new, old = read_site(source/"site.json"), prior(tag)
    after = Graph(read(source/"graph.json"))
    frame = read(source/"frame.json")
    natural = shape(raw["natural"])
    audits = read(source/"checks.json")
    other = paths[1]/"checks.json"
    repeated = read(other) if other.is_file() else {}
    audits["second_jvm_hash"] = repeated.get("plan_hash")
    audits["second_jvm_planning_seconds"] = repeated.get("planning_seconds")
    audits["same_plan_in_two_jvms"] = audits["plan_hash"] == audits["second_jvm_hash"]
    parks = union_all(new.parks)
    # For eligible-area scoring, both designations are excluded from dry land.
    new.parks.append(natural)
    report, blocks, grains, errors, spans = score(after, new)
    report["planning_seconds"] = audits["planning_seconds"]
    directory = HERE / tag
    directory.mkdir(exist_ok=True)
    write(directory/"scores.json", report)
    write(directory/"checks.json", audits)
    score_table(directory, new, report, REFERENCE_SCORES, tag, coverage_goal=.9)
    rows = report["districts"]
    fields = list(dict.fromkeys(key for row in rows.values() for key in row))
    with (directory/"scores.csv").open("w", newline="") as file:
        csv = DictWriter(file, fieldnames=["district", *fields], lineterminator="\n")
        csv.writeheader()
        csv.writerows({"district": name, **row} for name, row in rows.items())
    city = report["districts"]["whole city"]
    radius = new.radius
    bounds = (-radius, -radius, radius, radius)
    save(street_map(new, after, bounds, 1, f"{tag} · Framed C", frame["roads"], natural), directory/"whole.jpg")
    save(street_map(old[0], old[1], bounds, 1, f"{tag} · Earlier C", natural=old[2]), directory/"before.jpg")
    renderer = Renderer(after, new, blocks, grains, errors, spans, tag)
    renderer.panel(View("whole", "Whole city", bounds, 1), directory/"grains.png", True)
    montage([Image.open(directory/filename).resize((640, 644)) for filename in ("before.jpg", "whole.jpg", "grains.png")]).save(
        directory/"panels.jpg", quality=87)
    views = [(key, NAMES[key], focus(area, after.edges), COMPARISONS[key])
             for key, (area, _) in new.districts.items() if key in NAMES and not area.is_empty]
    views.append(("hub", "Hub", Point(frame["hub"]), "chicago"))
    if not parks.is_empty:
        views.append(("park", "Park edge", parks.boundary.interpolate(.4, normalized=True), "portland"))
    if audits["whole_loops"]:
        for index, edge in enumerate([e for e in after.edges if e.road == "local" and len(e.line.coords) >= 5], 1):
            views.append((f"loop-{index}", f"Post-war loop {index}", edge.line.centroid, "irvine"))
    for b in new.bridge_sites:
        views.append((b["id"], b["id"].replace("frame-", "Frame bridge "), LineString(b["span"]).interpolate(.5, normalized=True), "pittsburgh"))
    gallery = []
    for key, label, point, match in views:
        bounds = window(point.x, point.y)
        reference_site = read_site(REFERENCES/match/"site.json")
        reference_graph = Graph(read(REFERENCES/match/"graph.json"))
        reference_bounds = window(0, 0)
        if match == "pittsburgh":
            spans = [span for edge in reference_graph.edges for span in edge.bridge_lines()]
            if spans:
                middle = min(spans, key=lambda span: span.distance(Point(0, 0))).centroid
                reference_bounds = window(middle.x, middle.y)
        panels = [street_map(old[0], old[1], bounds, 2,
                             f"{label} · " + ("Earlier C (control)" if tag.endswith("1000") else "Task 26b"), natural=old[2]),
                  street_map(new, after, bounds, 2, f"{label} · Framed C", frame["roads"], natural),
                  street_map(reference_site, reference_graph, reference_bounds, 2, match.capitalize(), district=False)]
        save(montage(panels), directory/f"{key}.jpg")
        gallery.append(f'<a href="{key}.jpg"><img loading="lazy" src="{key}.jpg" alt="{escape(label)} comparison"></a>')
    park_share = parks.area / new.extent.area
    natural_share = natural.area / new.extent.area
    write(directory/"areas.json", {"park_share": park_share, "natural_share": natural_share,
                                  "natural_ha": natural.area/1e4})
    audit_counts = audits["street_cleanup"]
    status = (f"{percent(city['coverage_share'])} coverage, {percent(park_share)} parks and "
              f"{percent(natural_share)} natural land ({natural.area/1e4:.1f} ha). "
              f"{city['connected_components']} network components and {city['bridges']} scored bridges. "
              f"Parallel runs {audit_counts['parallel']}, stubs {audit_counts['stubs']}, "
              f"short main-road links {audit_counts['shortMain']}. "
              f"{audits['removed_metres']:.0f} m removed after growth. "
              f"{audits['planning_seconds']:.2f} s for frame, growth, relief target and street heights, "
              "with the older world audit running concurrently.")
    notes = escape(INSPECTIONS[tag])
    (directory/"index.html").write_text(f"""<!doctype html><meta charset="utf-8"><title>{tag} framed C</title>
<style>body{{font:16px system-ui;margin:2rem auto;max-width:1260px;padding:0 1rem;color:#273c43;background:#fbf9f2}}
img{{width:100%;margin:.3rem 0}} a{{color:#385c71}}</style>
<h1>{tag} · Framed C</h1><p>{status}</p><p>{notes}</p>
<p><a href="table.html">Band and reference table</a> · <a href="scores.json">Scores</a> · <a href="checks.json">Audits and hashes</a> ·
<a href="before.jpg">Earlier map</a> · <a href="whole.jpg">Framed map</a> · <a href="grains.png">Orientation grains</a></p>
<p>Rust marks the frame. Violet marks bridges. District fills show the core in peach, pre-war in sand, post-war in yellow-green, and commercial strips in rose. Greens distinguish parks and lighter natural land.</p>
<img src="panels.jpg" alt="Whole-city comparison and grains">
<h2>Matched crops at 2 pixels per metre</h2><p>The reference crop shows a comparable setting at the same scale.</p>
{''.join(gallery)}""")
    return tag, status


if __name__ == "__main__":
    entries = [result for tag in TASKS if (result := render(tag))]
    lines = "".join(f'<li><a href="{name}/index.html">{name}</a><p>{status}</p></li>' for name, status in entries)
    (HERE/"index.html").write_text(f"""<!doctype html><meta charset="utf-8"><title>Framed grown history</title>
<style>body{{font:16px system-ui;margin:2rem auto;max-width:68rem;padding:0 1rem;color:#273c43;background:#fbf9f2}}</style>
<h1>Task 27 · Framed grown history</h1><p>Preview comparison. The galleries link to matched crops, reference scores and audits.</p>
<ul>{lines}</ul>""")
