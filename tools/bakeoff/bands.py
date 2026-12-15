"""Task 9 target bands as supplied. Point targets and qualitative targets are displayed."""
DENSE = {
    "street_spacing_m": (60, 140), "arterial_spacing_m": (200, 800),
    "median_block_aspect": (1, 1.5), "intersections_km2": (60, 170),
    "share_4way": (.45, .57), "share_3way": (.35, .50), "share_dead_end": (0, .08),
    "mean_degree": (3.3, 3.5), "mean_segment_m": (60, 110), "grains": (1, 1),
    "grain_coherence": "Coherent", "circuity": (1.01, 1.03),
}
BANDS = {
    "dense": DENSE,
    "retail": {**DENSE, "street_spacing_m": (50, 70)},
    "prewar": {
        "median_block_short_m": (60, 120), "median_block_long_m": (120, 280),
        "median_block_aspect": (1.3, 3.5), "intersections_km2": (45, 90),
        "share_4way": (.30, .45), "share_3way": (.45, .55), "share_dead_end": (.08, .15),
        "mean_degree": (2.7, 3.2), "mean_segment_m": (110, 130), "grains": (1, 2),
        "circuity": (1.02, 1.04),
    },
    "postwar": {
        "arterial_spacing_m": (800, 1600), "median_block_aspect": "Irregular",
        "intersections_km2": (15, 45), "share_4way": (.10, .20), "share_3way": (.55, .65),
        "share_dead_end": (.20, .30), "mean_degree": (2.4, 2.7), "mean_segment_m": (140, 160),
        "order_phi": "Low order", "circuity": (1.06, 1.10),
    },
    "park": {},
    "whole": {
        "median_block_aspect": (1.3, 1.6), "share_4way": "About 33%", "share_3way": "About 55%",
        "share_dead_end": "About 12%", "mean_degree": "About 3.1", "median_segment_m": (82, 117),
        "entropy_nats": ((2.1, 2.65), (3.05, 3.25)), "order_phi": ((.65, .9), (.28, .43)),
        "circuity": (1.02, 1.08), "mileage_arterial": (.12, .28), "mileage_collector": (.06, .32),
        "mileage_local": (.62, .76), "betweenness_gini": (.6, .75), "grain_coherence": "About 0.96",
        "grain_boundary_interior": (.50, .73), "grain_neighbor_delta_deg": (9, 25),
        "park_share": (.05, .20), "median_park_ha": (.4, 2.8),
    },
}

LABELS = {
    "land_km2": "Land area (km²)", "connected_components": "Network components",
    "unserved_land_ha": "Land patches without any street (ha)",
    "unreached_land_share": "Land beyond 200 m of the main network",
    "nodes": "Scored nodes", "coverage_share": "Dry nonpark land within 100 m of a street",
    "covered_km2": "Covered area (km²)", "intersections_km2": "Intersections / covered km²",
    "grid_continuity_share": "Dry nonpark land near continuous grid streets",
    "intersections_eligible_km2": "Intersections / all dry nonpark km²",
    "share_4way": "4-way nodes", "share_3way": "3-way nodes", "share_dead_end": "Dead ends",
    "mean_degree": "Mean node degree", "segments": "Segments", "mean_segment_m": "Mean segment (m)",
    "median_segment_m": "Median segment (m)", "circuity": "Mean edge circuity", "blocks": "Closed blocks",
    "median_block_ha": "Median block area (ha)", "median_block_short_m": "Median short block side (m)",
    "median_block_long_m": "Median long block side (m)", "median_block_aspect": "Median block aspect ratio",
    "thin_block_share": "Closed blocks with effective width below 15 m",
    "street_spacing_m": "Median street spacing (m)", "arterial_spacing_m": "Median arterial spacing (m)",
    "entropy_nats": "Orientation entropy (nats)", "order_phi": "Orientation order φ", "grains": "Grains",
    "grain_order_phi": "Mileage-weighted order within grains φ",
    "dominant_grain_share": "Street mileage in the largest grain",
    "grain_coherence": "Grain coherence", "grain_coverage": "Street mileage inside grains",
    "grain_boundary_interior": "Grain boundary / interior street length",
    "grain_neighbor_delta_deg": "Mean neighbouring grain difference (°)",
    "betweenness_gini": "Edge betweenness Gini", "park_share": "Park share of land",
    "median_park_ha": "Median park (ha)", "non_bridge_water_edges": "Non-bridge edges over water",
    "junctions_in_buffer": "Junctions in shore buffer", "junctions_in_water": "Junctions in water",
    "bridges": "Mapped bridge spans", "bridge_budget": "Bridge budget",
    "bridge_sites_used": "Allowed sites used", "bridges_off_site": "Spans off site or class",
    "angle_stress": "Dense frontage with angle stress", "mileage_arterial": "Arterial mileage",
    "mileage_collector": "Collector mileage", "mileage_local": "Local mileage",
}

PERCENT = {metric for metric in LABELS if metric.startswith(("share_", "mileage_"))} | {
    "park_share", "angle_stress", "grain_coverage", "dominant_grain_share", "unreached_land_share",
    "coverage_share", "thin_block_share", "grid_continuity_share",
}


def format_value(metric, value):
    if value is None:
        return "—"
    if metric in PERCENT:
        return f"{100*value:.1f}%"
    if isinstance(value, int):
        return f"{value:,}"
    return f"{value:,.3f}".rstrip("0").rstrip(".")


def compare(metric, value, band):
    target = BANDS[band].get(metric)
    if target is None:
        return "—", ""
    if isinstance(target, str):
        return target, ""
    intervals = target if isinstance(target[0], tuple) else (target,)
    label = " / ".join("–".join(format_value(metric, v) for v in bounds) for bounds in intervals)
    if value is None:
        return label, "missing"
    return label, "within" if any(lo <= value <= hi for lo, hi in intervals) else "outside"
