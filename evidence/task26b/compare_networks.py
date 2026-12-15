"""Compare the Task 26 networks with growth repair using matched terrain and framing."""
import html
import json
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "task26"))
from panels import (EVIDENCE, audited_graph, layout_path, load_site,
                    make_row, read, read_layout, background, pavement_pairs, score)
from model import Site, parts
from shapely import union_all
from shapely.geometry import Point, shape
from shapely.ops import linemerge, polygonize

NOTES = {
    "4396-640": "The three crossings connect previously green parcels, with straight spans visible at the two outer banks. "
                "The fragmented core still reads as streets on separate banks. A long southern arterial bounds the new streets. "
                "The old waterfront loop is replaced by an angular bend.",
    "wet": "All three spans remain and the north and east grids still read. The core has fewer complete crossings "
           "of its grid, and the southern subdivision has an arterial and close-packed angular loops, with gaps "
           "toward the west. Some surviving north-side loops are smaller and more angular.",
    "4396-2000": "The new western span has a straight approach and serves a land pocket. Six of the seven "
                 "approved crossings never joined the retained network. The two Task 26 spans and much of the "
                 "grid east of the river are absent. Neither changed post-war enclosure has a close match. "
                 "An offline trial keeping both old crossings plus the new western one reduced discarded "
                 "street length to 4.2 km, but still covered only about 62% of eligible land. A larger trial "
                 "reached about 77% with seven crossings. Neither trial was applied.",
}


def inputs(radius, folder):
    if folder == "wet":
        dest = HERE / "wet-final-plan"
        site, park, natural = load_site(radius, True)
        return (site, park, natural, dest / "graph.json",
                read_layout(dest / "world-layout.dat", True), read(dest / "checks.json"))
    prefix = "indexed" if radius == 2000 else "final"
    run = f"task26b-{prefix}-{folder}-forward"
    world = EVIDENCE / "city-world" / run
    layout = layout_path(run)
    if (world / "seeded-inputs.json").exists() and layout.exists():
        input_file, graph = world / "seeded-inputs.json", world / "seeded-graph.json"
        source = "world plan"
    else:
        preview = EVIDENCE / "city-preview/task26b-tied"
        prefix = f"seed-4396-radius-{radius}"
        input_file = preview / f"{prefix}-inputs.json"
        graph = preview / f"{prefix}-graph.json"
        source = "preview plan; terrain backdrop from Task 26"
        layout = layout_path(f"task26-{folder}-forward")
    data = read(input_file)
    data["comparison_source"] = source
    data.update(name=folder, shores=[])
    for district in data["districts"]:
        district["name"] = district["band"]
    site = Site(data)
    park = union_all(site.parks)
    natural = shape(data["natural"])
    site.parks.append(natural)
    return (site, park, natural, graph, read_layout(layout, False), data)


def lines(graph):
    return union_all([edge.line for edge in graph.edges])


def write_audits():
    report = ["Task 26b whole-world verification", ""]
    for prefix, radius in (("final", 640), ("indexed", 2000)):
        for order in ("forward", "reverse", "shuffled"):
            run = f"task26b-{prefix}-4396-{radius}-{order}"
            path = EVIDENCE / "city-world" / run / "world-report.txt"
            report.extend((f"evidence/city-world/{run}/", ""))
            if not path.exists():
                report.extend(("No complete world audit at the time of this comparison.", ""))
                continue
            body = path.read_text().splitlines()
            report.append(body[0])
            report.extend(line for line in body if line.startswith(("Surveyed ", "Generated ",
                          "Largest immediate city bank rise", "Largest bridge rise"))
                          or " SHA-256 " in line or " = " in line and "failures" in line)
            report.append("")
    report.extend(("Wet site independent preview JVMs", ""))
    for run in ("wet-final-plan", "wet-final-jvm2"):
        audit = read(HERE / run / "checks.json")
        report.append(f"{run} plan SHA-256 {audit['hash']}; exact-column SHA-256 {audit['exactColumns']['hash']}")
    audit = read(HERE / "wet-final-plan/checks.json")
    checks, exact = audit["checks"], audit["exactColumns"]
    report.append("Maximum grades " + ", ".join(f"{name.lower()} {grade:.2%}"
                  for name, grade in checks["maximumGrade"].items()))
    report.append(f"Maximum landing grade {checks['maximumLandingGrade']:.2%}; "
                  f"maximum centreline step {checks['maximumStep']} blocks.")
    report.append("Bridge minimum clearances " + ", ".join(str(row["minimumClearance"])
                  for row in checks["bridges"]) + " blocks.")
    for title, key in (("Block columns", "blockColumns"), ("Block errors", "blockErrors"),
                       ("Water level steps", "waterSteps"), ("Water mask changes", "waterMaskChanges"),
                       ("Blend conflicts", "blendConflicts"), ("Water conflicts", "waterConflicts"),
                       ("Tallest inherited bank (m)", "tallestBank")):
        value = exact[key]
        report.append(f"{title} {len(value) if isinstance(value, list) else value}")
    (HERE / "world-audits.txt").write_text("\n".join(report) + "\n")


def comparison(folder):
    wet = folder == "wet"
    radius = 2000 if wet else int(folder.split("-")[-1])
    old = EVIDENCE / "task26" / folder
    site, park, natural, graph_file, layout, audit = inputs(radius, folder)
    old_site, _, _ = load_site(radius, wet)
    before26 = audited_graph(old / "before-graph.json", old_site, wet)
    after26 = audited_graph(old / "graph.json", old_site, wet)
    now = audited_graph(graph_file, site, wet)
    old_layout = read_layout(old / "world-layout.dat" if wet
                             else layout_path(f"task26-{folder}-forward"), wet)
    assert old_layout[0] == layout[0]
    backgrounds = [background(old_layout), background(layout)]
    old_streets = lines(after26)
    missing = float(lines(before26).difference(old_streets.buffer(.005)).length)
    scores, *_ = score(now, site)
    original_scores, *_ = score(before26, old_site)
    cleanup_scores, *_ = score(after26, old_site)
    old_audit = (read(old / "checks.json")["streetCleanup"] if wet else
                 read(old / "street-cleanup.json"))
    stats = dict(scores=scores, before_task26=original_scores["districts"],
                 after_task26=cleanup_scores["districts"], previous_cleanup_metres=missing,
                 previous_checks=old_audit,
                 source=audit.get("comparison_source", "wet preview"),
                 generation_finish=audit.get("growth_finish", audit.get("growthFinish")),
                 checks=audit.get("street_cleanup", audit.get("streetCleanup")),
                 planned_pavement_violations=None if audit.get("comparison_source", "").startswith("preview")
                 else len(pavement_pairs(layout)),
                 natural_hectares=natural.area/1e4, natural_share=natural.area/site.extent.area,
                 park_share=park.area/site.extent.area)
    if not stats["source"].startswith("preview"):
        grid = np.arange(-radius, radius+1)
        inside = grid[:, None]**2 + grid[None, :]**2 <= radius**2
        old_columns, old_marks = old_layout[1:3]
        columns, marks = layout[1:3]
        unpaved = inside & (old_marks[0] == 0) & (marks[0] == 0)
        stats["unchanged_surfaces"] = dict(
            columns_checked=int(np.count_nonzero(inside)),
            water_differences=int(np.count_nonzero(inside & (old_columns[..., 1] != columns[..., 1]))),
            base_height_differences=int(np.count_nonzero(inside & (
                (old_columns[..., 0] != columns[..., 0]) | (old_columns[..., 2] != columns[..., 2])))),
            unpaved_surface_differences=int(np.count_nonzero(unpaved & (old_columns[..., 3] != columns[..., 3]))))
    out = HERE / folder
    out.mkdir(exist_ok=True)

    rows = []
    make_row(rows, backgrounds, [after26, now], radius, 0, 0, radius, "Whole city", size=420)
    core = next(area for area, band in site.districts.values() if band == "dense")
    eligible_core = core.intersection(site.land).difference(natural)
    centre = eligible_core.centroid if not eligible_core.is_empty else core.centroid
    if not eligible_core.covers(centre):
        points = map(Point, now.nodes.values())
        built = [point for point in points if eligible_core.covers(point)]
        if built:
            centre = min(built, key=centre.distance)
    make_row(rows, backgrounds, [after26, now], radius, centre.x, centre.y,
             max(170, radius * .23), "Core", size=420)
    old_planned = lines(before26)
    previous_buffer = old_streets.buffer(.005)
    current_faces = list(polygonize(lines(now)))
    postwar = next(area for area, band in old_site.districts.values() if band == "postwar")
    lost = [poly for poly in polygonize(old_planned)
            if postwar.covers(poly.representative_point())
            and poly.boundary.difference(previous_buffer).length > 1]
    matched_enclosures = []
    for index, poly in enumerate(sorted(lost, key=lambda p: (p.centroid.y, p.centroid.x)), 1):
        point = poly.representative_point()
        replacement = any(f.intersection(poly).area > poly.area * .55
                          and f.area < poly.area * 2.5 for f in current_faces)
        matched_enclosures.append(dict(number=index, matched=replacement,
                                       x=point.x, z=point.y, area_m2=poly.area))
        extent = max(95, max(poly.bounds[2]-poly.bounds[0], poly.bounds[3]-poly.bounds[1]) * .75)
        make_row(rows, backgrounds, [before26, now], radius, point.x, point.y, extent,
                 f"Changed post-war enclosure {index} · {'enclosure retained' if replacement else 'no close enclosure match'}")
    previous_spans = union_all([span for e in after26.edges for span in e.bridge_lines()]).buffer(4)
    spans = [s for e in now.edges for s in e.bridge_lines()]
    crossings = list(parts(linemerge(spans), "LineString")) if spans else []
    stats["changed_postwar_enclosures"] = matched_enclosures
    centres = [span.interpolate(.5, normalized=True) for span in crossings]
    stats["crossings"] = [dict(number=i + 1, x=centre.x, z=centre.y, deck_span_metres=span.length,
                               new=not previous_spans.covers(centre))
                          for i, (centre, span) in enumerate(zip(centres, crossings))]
    stats["minimum_crossing_spacing_metres"] = min(
        (first.distance(second) for i, first in enumerate(centres) for second in centres[i+1:]),
        default=None)
    for i, span in enumerate(crossings, 1):
        middle = span.interpolate(.5, normalized=True)
        extent = max(110, span.length)
        make_row(rows, backgrounds, [after26, now], radius, middle.x, middle.y, extent,
                 f"Crossing {i} · {'retained' if previous_spans.covers(middle) else 'new'}", size=420)
        # A wider frame shows the streets and the dry land the crossing reaches.
        if not previous_spans.covers(middle):
            make_row(rows, backgrounds, [after26, now], radius, middle.x, middle.y, max(275, radius * .23),
                     f"Crossing {i} · surrounding land", size=420)
    for stale in out.glob("pair-*.png"):
        stale.unlink()
    panels = []
    for index, row in enumerate(rows, 1):
        path = out / f"pair-{index:02}.png"
        row.save(path, optimize=True)
        panels.append(path.relative_to(HERE))
    (out / "scores.json").write_text(json.dumps(stats, indent=2, allow_nan=False) + "\n")
    return stats, panels


def main(folders):
    write_audits()
    doc = ['<!doctype html><meta charset="utf-8"><title>Network repair</title>',
           '<style>body{font:16px system-ui;max-width:75rem;margin:2rem auto}'
           'img{max-width:100%;height:auto;display:block;margin:.75rem 0}</style>',
           '<h1>Network repair</h1><p>Matched framing, north up. Loop crops show streets '
           'before Task 26 pruning on the left and the repaired plan on the right. '
           'Other panels use the finished Task 26 plan on the left. Green includes parks and natural land.</p>'
           '<p>The original 640 crossing entered a 0.67 ha parcel. One landing was about 126 m '
           'from a usable street, so the crossing never attached. The old search followed the '
           'planned river and missed native-water channels cutting off three parcels of 15.6–21.0 ha. '
           'The contrasting Task 22 preview used deliberately placed crossings and edited water. The '
           'self-generated cities inherit the 16 m water survey, which cuts off other parcels.</p>'
           '<p>Growth tests proposed streets for no more than 45 m of close parallel alignment '
           'within 12 degrees, with separation of 60 m in the core and strip, 70 m in pre-war and '
           '80 m in post-war. Main-road junctions need 60 m of separation. The final audit still '
           'finds intersections formed during graph assembly and unused ends. Crossing search '
           'includes inherited channels, screens straight dry approaches and crossing angles of '
           'about 70 degrees, and keeps crossings at least 500 m apart. It prioritizes dry parcels '
           'at least 2% of the city footprint (2.57 ha at 640 and 25.13 ha at 2,000).</p>'
           '<p><a href="world-audits.txt">World audits and hashes</a> · '
           '<a href="client-thread-dump.txt">Screenshot client stall</a></p>']
    for folder in folders:
        stats, panels = comparison(folder)
        districts = stats["scores"]["districts"]
        city = districts["whole city"]
        finish = stats["generation_finish"]
        core = next(row for row in districts.values() if row["band"] == "dense")
        old_core = next(row for row in stats["before_task26"].values() if row["band"] == "dense")
        postwar = next(row for row in districts.values() if row["band"] == "postwar")
        checks = stats["checks"]["after"]
        previous = stats["previous_checks"]["after"]
        enclosures = stats["changed_postwar_enclosures"]
        doc.extend((f'<h2>{html.escape(folder)}</h2>',
                    f'<p>{html.escape(stats["source"].capitalize())}.</p>',
                    f'<p>Coverage {city["coverage_share"]:.1%}. Park {stats["park_share"]:.1%}. '
                    f'Natural land {stats["natural_hectares"]:.2f} ha ({stats["natural_share"]:.1%}). '
                    f'Park plus natural land {stats["park_share"]+stats["natural_share"]:.1%}. '
                    f'Bridges {city["bridges"]}. Task 26 removed {stats["previous_cleanup_metres"]:.0f} m '
                    'from the prior network (retained geometry matched within 5 mm).</p>',
                    f'<p>The Task 26 deletion pass is off. Normal graph finishing pruned '
                    f'{finish["prunedMetres"]:.0f} m of ends and discarded '
                    f'{finish["disconnectedMetres"]:.0f} m of disconnected streets.</p>',
                    f'<p><a href="{folder}/scores.json">Street, pavement and bake-off checks</a></p>'))
        doc.append(f'<p>Parallel runs {previous["parallel"]} to {checks["parallel"]}, '
                   f'stubs {previous["stubs"]} to {checks["stubs"]}, '
                   f'main-road links under 60 m {checks["shortMain"]} '
                   f'(Task 26 counted {previous["shortMain"]} under its own threshold). Core continuity '
                   f'{old_core["grid_continuity_share"]:.1%} before Task 26 and '
                   f'{core["grid_continuity_share"]:.1%} now. Thin blocks {city["thin_block_share"]:.1%}. '
                   f'Post-war four-way {postwar["share_4way"]:.1%}, dead-end {postwar["share_dead_end"]:.1%}.</p>')
        doc.append(f'<p>Components {city["connected_components"]}. Road overlaps with water '
                   f'{city["non_bridge_water_edges"]}. Junctions in the shore buffer {city["junctions_in_buffer"]}. '
                   f'Planned pavement step violations {stats["planned_pavement_violations"] if stats["planned_pavement_violations"] is not None else "pending"}.</p>')
        doc.append(f'<p>{sum(row["matched"] for row in enclosures)} of {len(enclosures)} changed '
                   'post-war enclosures have a close replacement. The comparison polygonizes streets within '
                   'the post-war district and compares overlapping faces.</p>')
        if folder in NOTES:
            doc.append(f'<p>{html.escape(NOTES[folder])}</p>')
        for path in panels:
            doc.append(f'<a href="{path}"><img src="{path}" alt="Matched network crop"></a>')
    (HERE / "index.html").write_text("\n".join(doc) + "\n")


if __name__ == "__main__":
    main(sys.argv[1:])
