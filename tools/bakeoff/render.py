"""Draw the same two panels for planned and reference networks."""
import colorsys
from dataclasses import dataclass
import math
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont
from shapely import STRtree
from shapely.geometry import LineString, Point, box
from shapely.ops import unary_union

from metrics import crosses_site
from model import CLASSES, parts

PAPER = "#edf0ec"
LAND = "#f8f5ed"
WATER = "#80b9d6"
PARK = "#a8c99c"
ROADS = {"arterial": ("#5b323d", 5), "collector": ("#94614d", 3), "local": ("#59636c", 2)}
BLOCK_COLORS = ("#ead4b8", "#e8dabe", "#e9e3d1", "#dfe3d7", "#cfdace")
BLOCK_AREA_HA = (0.25, 0.5, 1, 2)
BRIDGE = "#b36710"
ALLOWED = "#075a72"
ERROR = "#ba2454"


def grain_color(angle):
    hue = (angle / 90 + 0.09) % 1
    return tuple(round(255*v) for v in colorsys.hsv_to_rgb(hue, 0.36, .89))


def font(size, bold=False):
    names = ("Arial Bold.ttf", "DejaVuSans-Bold.ttf") if bold else ("Arial.ttf", "DejaVuSans.ttf")
    for name in names:
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            continue
    return ImageFont.load_default(size=size)


@dataclass
class View:
    key: str
    title: str
    bounds: tuple
    zoom: int


def slug(name):
    return name.lower().replace(" ", "-")


def views(site, include_focus=True):
    r = site.radius
    result = [View("whole", "Whole area", (-r, -r, r, r), 1)]
    if not include_focus:
        return result
    # Districts can span most of the disk. Use a representative 800m crop
    # with the district outlines visible in the whole-area panel.
    choices = {"Dense core": (35, -330), "Commercial strip": (-855, 5),
               "Pre-war residential": (-700, -1030), "Post-war residential": (-1000, 1010),
               "Park": (315, 625), "reference": (0, 0)}
    for name, (area, _) in site.districts.items():
        if name in choices:
            x, y = choices[name]
        else:
            x, y = area.representative_point().coords[0]
        half = 400 / site.scale
        result.append(View(slug(name), name.capitalize() if name == "reference" else name,
                           (x-half, y-half, x+half, y+half), 2))
    if not site.districts and site.bridge_budget is None:
        half = 450 / site.scale
        result.append(View("river-focus", "River junction", (-half, -half, half, half), 2))
    for a in site.bridge_sites:
        axis = LineString(a["coordinates"])
        x, y = axis.interpolate(0.5, normalized=True).coords[0]
        left, top, right, bottom = axis.bounds
        half = max(215 / site.scale, max(right-left, bottom-top) / 2 + 60 / site.scale)
        result.append(View(a["id"], a["id"].replace("-", " ").capitalize(),
                           (x-half, y-half, x+half, y+half), 2))
    return result


class Renderer:
    def __init__(self, graph, site, blocks, grains, errors, spans, title=None):
        self.site = site
        self.graph = graph
        self.title = title or site.name
        self.edges = [e.line for e in graph.edges]
        self.edge_tree = STRtree(self.edges)
        self.blocks = blocks
        self.grains = grains
        self.errors = [piece for _, lines in errors for piece in lines]
        self.spans = [span for span, _ in spans]
        self.off_site = [span for span, road in spans if site.bridge_budget is not None
                         and not any(crosses_site(span, road, slot, site.scale) for slot in site.bridge_sites)]
        rim = site.extent.boundary.buffer(1)
        self.district_lines = [unary_union([p.boundary for p in parts(area, "Polygon")]).difference(rim)
                               for area, _ in site.districts.values()] if site.bridge_budget is not None else []
        self.junctions = [xy for node, xy in graph.nodes.items()
                          if len(graph.adj[node]) >= 3 and site.buffer.covers(Point(xy))]

    def panel(self, view, output, show_grains):
        x0, y0, x1, y1 = view.bounds
        z = view.zoom
        margin = 24
        top = 104
        w = math.ceil((x1-x0)*z)
        h = math.ceil((y1-y0)*z)
        geo = box(*view.bounds)
        map_image = Image.new("RGB", (w, h), PAPER)
        draw = ImageDraw.Draw(map_image)

        def points(coords):
            return [(round((x-x0)*z), round((y-y0)*z)) for x, y in coords]

        def filled(geom, color, hole=None):
            if geom.is_empty or not geom.intersects(geo):
                return
            for p in parts(geom.intersection(geo), "Polygon"):
                draw.polygon(points(p.exterior.coords), fill=color)
                if hole:
                    for ring in p.interiors:
                        draw.polygon(points(ring.coords), fill=hole)

        def strokes(geom, color, px=1):
            for line in parts(geom, "LineString"):
                draw.line(points(line.coords), fill=color, width=px, joint="curve")

        filled(self.site.extent, LAND)
        if show_grains:
            for grain in self.grains:
                filled(grain.polygon, grain_color(grain.angle))
        else:
            for b in self.blocks:
                size = b.polygon.area * self.site.scale**2 / 1e4
                color = BLOCK_COLORS[sum(size >= threshold for threshold in BLOCK_AREA_HA)]
                filled(b.polygon, color)
            for park in self.site.parks:
                filled(park, PARK)
        filled(self.site.water, WATER, LAND)

        edge_indices = sorted(self.edge_tree.query(geo))
        for road in reversed(CLASSES):
            color, width = ROADS[road] if not show_grains else ("#52626a", 1 if road == "local" else 2)
            for index in edge_indices:
                if self.graph.edges[index].road == road:
                    strokes(self.edges[index], color, width*z)
        if not show_grains:
            for span in self.spans:
                if span.intersects(geo):
                    strokes(span, BRIDGE, 4*z)
            for span in self.off_site:
                if span.intersects(geo):
                    strokes(span, ERROR, 2*z)
            for line in self.errors:
                if line.intersects(geo):
                    strokes(line, ERROR, 4*z)
            for x, y in self.junctions:
                if x0 <= x <= x1 and y0 <= y <= y1:
                    px, py = points([(x, y)])[0]
                    r = 2*z
                    draw.ellipse((px-r, py-r, px+r, py+r), fill=ERROR)

        if self.site.bridge_budget is not None:
            for line in self.district_lines:
                strokes(line.intersection(geo), "#608d7d")
            for bridge in self.site.bridge_sites:
                line = LineString(bridge["coordinates"])
                if line.intersects(geo):
                    strokes(line, ALLOWED, 2*z)
                    for px, py in points(bridge["span"]):
                        draw.ellipse((px-4*z, py-4*z, px+4*z, py+4*z), outline=ALLOWED, width=2*z)

        image = Image.new("RGB", (w+2*margin, h+top+88), "#fcfbf7")
        image.paste(map_image, (margin, top))
        ui = ImageDraw.Draw(image)
        title = "Street network and blocks" if not show_grains else "Street orientation grains"
        ui.text((margin, 16), title, font=font(29, True), fill="#223840")
        ui.text((margin, 57), f"{self.title}  /  {view.title}",
                font=font(18), fill="#42565b")
        ui.text((w-17, top+13), "N ↑", font=font(16, True), fill="#213740")

        bar_m = 100 if z == 2 else 250
        bar = round(bar_m*z/self.site.scale)
        y = h+top+17
        ui.line((margin, y, margin+bar, y), fill="#223840", width=3)
        ui.text((margin+bar+8, y-9), f"{bar_m} m", fill="#223840", font=font(14))
        legend = [(WATER, "Water")]
        if show_grains:
            for angle in (0, 22.5, 45, 67.5):
                legend.append((grain_color(angle), f"{angle:g}°"))
            legend.append((LAND, "No grain"))
        else:
            legend.extend((color, road.capitalize()) for road, (color, _) in ROADS.items())
            legend += [(BRIDGE, "Bridge"), (ERROR, "Water or site issue"), (PARK, "Park")]
        if self.site.bridge_sites:
            legend.append((ALLOWED, "Allowed axis"))
        cursor = margin
        for color, label in legend:
            ui.rectangle((cursor, y+20, cursor+12, y+32), fill=color, outline="#52626a")
            ui.text((cursor+18, y+18), label, font=font(14), fill="#223840")
            cursor += ui.textlength(label, font=font(14)) + 34
        if not show_grains:
            cursor = margin
            for color, label in zip(BLOCK_COLORS, ("<0.25", "0.25–0.5", "0.5–1", "1–2", "≥2 ha")):
                ui.rectangle((cursor, y+45, cursor+12, y+57), fill=color, outline="#52626a")
                ui.text((cursor+18, y+43), label, font=font(14), fill="#223840")
                cursor += ui.textlength(label, font=font(14)) + 34
            ui.text((cursor, y+43), "Block area", font=font(14), fill="#223840")
        image.save(output, optimize=True)

    def render(self, output, include_focus):
        output = Path(output)
        result = views(self.site, include_focus)
        for view in result:
            for label in ("network", "grains"):
                self.panel(view, output/f"{view.key}-{label}.png", label == "grains")
        return result


def contact_sheet(output, views):
    """Keep both panels side by side for visual checks, linked to native PNGs in the gallery."""
    output = Path(output)
    tile = 440
    image = Image.new("RGB", (tile*2+36, (tile+32)*len(views)+20), "#fcfbf7")
    ui = ImageDraw.Draw(image)
    for i, view in enumerate(views):
        y = 20+i*(tile+32)
        ui.text((12, y), view.title, font=font(18, True), fill="#223840")
        for j, label in enumerate(("network", "grains")):
            with Image.open(output/f"{view.key}-{label}.png") as panel:
                panel.thumbnail((tile, tile), Image.Resampling.LANCZOS)
                image.paste(panel, (12+j*(tile+12), y+27))
    image.save(output/"panels.jpg", quality=92)
