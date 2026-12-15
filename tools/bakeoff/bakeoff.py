"""Run the preview-only street network bake-off."""
import argparse
import csv
from pathlib import Path

from fixed_site import make_site
from metrics import score
from model import Graph, Site, read, write
from render import Renderer, contact_sheet
from report import score_table
from tiger import REFERENCES, make_reference

REFERENCE_ROOT = Path(__file__).resolve().parents[2] / "evidence" / "task11"


def run(site_path, graph_path, output, crops=True, references=REFERENCE_ROOT):
    data = read(graph_path)
    site, graph = Site(read(site_path)), Graph(data)
    site.validate_bridges()
    title = data.get("name", site.name)
    output.mkdir(parents=True, exist_ok=True)
    report, blocks, grains, errors, spans = score(graph, site)
    write(output/"scores.json", report)
    score_table(output, site, report, references, title)
    rows = [{"district": name, **measures} for name, measures in report["districts"].items()]
    with (output/"scores.csv").open("w", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    renderer = Renderer(graph, site, blocks, grains, errors, spans, title)
    rendered = renderer.render(output, crops)
    contact_sheet(output, rendered)
    print(f"{output} {graph.hash}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True, dest="command")
    prepare = commands.add_parser("site", help="Build fixed site inputs and baseline from the Java export")
    prepare.add_argument("raw", type=Path)
    prepare.add_argument("output", type=Path)
    prepare.add_argument("--bridge-layout", type=Path, default=REFERENCE_ROOT / "baseline" / "site.json")
    prepare.add_argument("--site-only", action="store_true", help="Skip the baseline graph")
    references = commands.add_parser("tiger", help="Load the four TIGER references")
    references.add_argument("output", type=Path)
    references.add_argument("--cache", type=Path, default=Path("evidence/task9/tiger"))
    panel = commands.add_parser("score", help="Score and render any graph on any fixed site")
    panel.add_argument("site", type=Path)
    panel.add_argument("graph", type=Path)
    panel.add_argument("output", type=Path)
    panel.add_argument("--whole-only", action="store_true")
    panel.add_argument("--references", type=Path, default=REFERENCE_ROOT)
    table = commands.add_parser("table", help="Refresh reference comparisons without rerendering")
    table.add_argument("site", type=Path)
    table.add_argument("output", type=Path)
    table.add_argument("--references", type=Path, default=REFERENCE_ROOT)
    args = parser.parse_args()
    if args.command == "site":
        make_site(args.raw, args.output, args.bridge_layout, args.site_only)
    elif args.command == "tiger":
        for reference in REFERENCES:
            make_reference(args.cache, args.output, reference)
    elif args.command == "table":
        site = Site(read(args.site))
        site.validate_bridges()
        score_table(args.output, site, read(args.output / "scores.json"), args.references)
    else:
        run(args.site, args.graph, args.output, not args.whole_only, args.references)


if __name__ == "__main__":
    main()
