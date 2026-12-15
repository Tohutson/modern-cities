"""Write a portable HTML score table for each render run."""
from html import escape
from bands import LABELS, compare, format_value
from model import read

REFERENCES = {
    "dense": ("chicago", "Chicago Loop"), "retail": ("chicago", "Chicago Loop"),
    "prewar": ("portland", "Inner Southeast Portland"), "postwar": ("irvine", "Woodbridge"),
    "whole": ("pittsburgh", "Three Rivers"),
}


def matching_references(root):
    result = {}
    for band, (key, name) in REFERENCES.items():
        path = root / key / "scores.json"
        if path.exists():
            rows = read(path)["districts"]
            result[band] = name, rows.get("reference", rows["whole city"]) if band != "whole" else rows["whole city"]
    return result


def score_table(output, site, report, reference_root, title=None, coverage_goal=.95):
    references = matching_references(reference_root)
    title = title or site.name
    columns = report["districts"]
    headers = []
    for name, data in columns.items():
        ref = references.get(data["band"])
        match = f'<small>Reference · {escape(ref[0])}</small>' if ref else '<small>No matched reference</small>'
        headers.append(f'<th scope="col">{escape(name.title())}{match}</th>')
    rows = []
    for metric, label in LABELS.items():
        cells = []
        for data in columns.values():
            value = data[metric]
            target, status = compare(metric, value, data["band"])
            ref = references.get(data["band"])
            target = f'<small>Band {escape(target)}</small>' if target != "—" else ""
            if ref:
                target += f'<small>Ref {format_value(metric, ref[1].get(metric))}</small>'
            if metric in ("street_spacing_m", "arterial_spacing_m") and (data["coverage_share"] or 0) < 0.5:
                reason = 'No dry nonpark area' if data['coverage_share'] is None else 'Below 50% coverage'
                target += f'<small>{reason}</small>'
            cells.append(f'<td class="{status}">{format_value(metric, value)}{target}</td>')
        rows.append(f'<tr><th scope="row">{escape(label)}</th>{"".join(cells)}</tr>')
    timing = format_value("seconds", report["planning_seconds"])
    checks = report.get("candidate_checks")
    check_summary = ""
    if checks is not None:
        outcomes = ["pass" if checks[key] else "fail" for key in
                    ("one_connected_network", "zero_water_errors", "within_bridge_budget")]
        coverage = report["districts"]["whole city"]["coverage_share"] or 0
        outcomes.append("pass" if coverage >= coverage_goal else "fail")
        check_summary = ("<p>One connected network · {}. Zero water errors · {}. "
                         f"Within bridge budget · {{}}. {coverage_goal:.0%} coverage · {{}}.</p>").format(*outcomes)
    (output / "table.html").write_text(f'''<!doctype html>
<html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>{escape(title)} street metrics</title>
<style>
body {{font: 16px system-ui; margin: 2rem auto; max-width: 86rem; padding: 0 1rem; color: #223840; background: #fcfbf7}}
h1 {{font-size: 1.75rem}} code {{overflow-wrap: anywhere}} table {{border-collapse: collapse; width: 100%}}
th, td {{border-bottom: 1px solid #daddd5; padding: .6rem .45rem; text-align: left; vertical-align: top}}
tbody tr:nth-child(odd) {{background: #f1f2ec}} small {{display: block; line-height: 1.25}}
.within {{color: #245d44}} .outside {{color: #943c2a}} .missing {{color: #66566b}}
.scroll {{overflow-x: auto}}
</style>
<h1>{escape(title)} street metrics</h1>
<p><a href="panels.jpg">Panel pairs</a> · <a href="scores.csv">CSV</a> · <a href="scores.json">JSON</a></p>
<p>Band targets and measured reference values appear below each result. Chicago is also the retail proxy. The park has no matched reference. Green values are within a numeric band and red values are outside it. The two whole-city orientation bands describe grid-led and mixed cities.</p>
<p>Graph SHA-256 <code>{report['graph_sha256']}</code>. Planning time in seconds {timing}. Betweenness roots {report['centrality_roots']}. Frontage angle tolerance ±{report['angle_tolerance_degrees']}°.</p>
<p>Coverage uses dry nonpark area within 100 m of dry nonpark streets. Spacing is unscored below 50% coverage.
Grid continuity is the share of dry nonpark land within 75 m of a street run at least 180 m long that passes through at least two junctions. Each segment's bearing stays within 15° of the run's starting bearing and its length is at most 1.035 times its chord. Bridge edges are excluded.
TIGER arterial spacing uses named surface routes. Thin block share counts street faces whose effective width (twice area divided by perimeter) is under 15 m.</p>
{check_summary}
<div class="scroll"><table><thead><tr><th scope="col">Measure</th>{''.join(headers)}</tr></thead>
<tbody>{''.join(rows)}</tbody></table></div>
</html>''', encoding="utf-8")
