# Modern Cities

Modern Cities is a Fabric mod for Minecraft 26.2. Its goal is to generate modern US cities
a player can walk around and believe in. A city will have a connected street network with a
clear hierarchy, street-facing lots and buildings, distinct districts, and believable grades.
Roads and sidewalks will have smooth walking routes and enough headroom. Everything will
have support, water will flow where intended, and the same seed will produce the same city.

## City-first generation

- The city goes on the nearest suitable, mostly land site to vanilla's climate-based spawn target. Oceans
  stay intact, and player spawn moves into the city.
- The city shapes its own ground, including all underground space within its footprint.
  That ground has no caves or other underground features. At the edge, it blends smoothly
  into untouched vanilla terrain.
- The radius is adjustable. As the radius grows, the centre gets denser and the maximum
  building height rises along a sigmoid curve.
- The planner keeps inland vanilla water and adds a river before growing the street network.
  The river joins a suitable vanilla outlet or ends in a lake. The city then designs gentle
  relief around the streets and uses exact vanilla columns at the blend rim.
- Streets and junctions share a gently graded surface. The world builds streets, sidewalks,
  bridge piers, and finished waterfront edges from that plan.

## Development

Use Java 25. Build with `./gradlew build` and launch the development client with
`./gradlew runClient`. The mod uses Fabric API's lifecycle events.

## Headless plan preview

```sh
./gradlew runCityPreview -PpreviewSeed=2026 -PpreviewRadii=192,448 -PpreviewRun=seed-2026
```

Use a signed 64-bit seed, one or more radii from 128 to 640 blocks, and a fresh run name.
The task writes PNGs and a timing report under `evidence/city-preview/<run>/`. A scratch
Minecraft 26.2 server finds vanilla's climate-based spawn target and samples base terrain.
The mod reads terrain to plan and render the city. The scratch world retains vanilla terrain
and spawn.

The preview and world check the same 32-block grid outward from vanilla's spawn target.
A site needs a dry centre, no ocean on the sampled footprint and at least 85% land by
default. Gentler blend rings win ties at the same distance. Within 2,048 blocks, the
search tries the requested radius, then smaller radii in 32-block steps, stopping at
75% of the request rounded up or 128 blocks, whichever is larger. At the floor radius
it can search out to 32,768 blocks. Each candidate must pass blend screening before selection returns. Set `-PpreviewMinLand` to a fraction greater than zero and at
most one to change the preview's minimum land share.

The image draws the same block-resolution layout used in the world, with water, shaded
ground, streets and parkland. The report includes the layout hash, and the accompanying
JSON shows the site inputs generated from the seed.

## Street network bake-off

The bake-off compares plan graphs on the fixed [2 km site](evidence/task11/baseline/site.json).
Use Python 3.11 or later and install `tools/bakeoff/requirements.txt` in a virtual environment.

```sh
python tools/bakeoff/bakeoff.py score evidence/task11/baseline/site.json path/to/graph.json evidence/my-network
./gradlew --offline exportBakeoffBaseline -PbakeoffOutput=evidence/rebuilt/raw.json
python tools/bakeoff/bakeoff.py site evidence/rebuilt/raw.json evidence/rebuilt/baseline
python tools/bakeoff/bakeoff.py tiger evidence/task11
```

`exportBakeoffBaseline` runs the retired street planner with standalone terrain sampling. The fixed
preview supplies an 80-block planned river and bypasses the production site selector. The site
command validates the saved bridge layout against the surveyed land, water and park. `tiger`
downloads 2025 TIGER/Line roads, water and park landmarks and writes a site/graph pair for each
reference. Run `score` on each pair to regenerate the tables and two-panel maps.

The JSON graph format uses `version: 1`, `planning_seconds` (optional), `clipped_nodes` (optional),
and `edges`. Each edge has two node IDs in `nodes`, ordered `coordinates` from its first node to its
second, `class` (`arterial`, `collector`, or `local`), and optional `bridges` as [start, end] fractions
of distance along the polyline. Reuse a node ID only where roads connect. Insert junctions as nodes
and keep curve vertices inside polylines. The input builders join same-class degree-two links and
mark artificial endpoints at the clipping circle. Coordinates are relative to the site centre, with
x east and z south. Site geometry fields use GeoJSON with these same planar units. `metres_per_unit`
sets scale once. The fixed site uses one metre per block.

The tables count junctions of degree three or more per covered dry nonpark km². Coverage is the eligible land within 100 m of dry nonpark
streets. Spacing is withheld below 50% coverage. The full eligible-area junction density is also reported. Node shares include real dead ends
and exclude degree-two connectors and clip endpoints. Blocks are closed dry street faces and use
minimum rotated rectangles for aspect and side lengths. Thin block share counts faces with
effective width (twice area divided by perimeter) under 15 m. Spacing probes measure the median separation
to nearby parallel streets. For TIGER spacing only, overlapping parallel carriageways are
represented by their shared centreline. Arterial spacing uses distinct named S1200 surface
corridors on the same bank. A map with no comparable labelled pair has no measured arterial spacing. Orientation entropy counts each segment chord and its
reverse. The grain map groups coherent 200 m cells by orientation modulo 90°, with a 12° joining
cutoff. Grain counts and mileage-weighted local order include patches with at least 200 m and 3%
of district street mileage. Boundary mileage is measured within 25 m of shared grain boundaries. Edge betweenness uses distance-weighted
shortest paths and up to 192 reproducibly selected roots. Dense frontage uses street lengths as a
proxy and a ±3° tolerance relative to the build lattice. Reference road classes and bridge spans are
inferred from TIGER categories and line geometry. Reference timing measures road import and
normalization. Baseline timing covers the street planner after terrain and water preparation.

To reproduce the terrain screening used for the Task 13 bake-off in a standalone JVM, run
`./gradlew --offline exportBakeoffProductionSite -PbakeoffSeed=SEED -PbakeoffOutput=evidence/rebuilt/raw.json`.
This runs the fixed-radius land check and water planner on vanilla samples. Regular city
previews and worlds also check the final blend and apply the radius fallback. Use
`python tools/bakeoff/bakeoff.py site evidence/rebuilt/raw.json evidence/rebuilt --site-only --bridge-layout PATH`
to freeze the survey with an approved bridge layout.

Every candidate must form one connected street network. Only arterial bridges at listed sites
may cross water, within the bridge budget, with no junctions in the shore buffer. Reports also
show entirely unserved land polygons and the share of land beyond 200 m of the largest network
within each land polygon.

Export a bake-off preview with `./gradlew --offline exportBakeoffCandidate -PbakeoffCandidate=A
-PbakeoffOutput=evidence/task11/A/graph.json` (use `A`, `B`, or `C` on one command line).
The preview uses the corrected Task 11 site by default. Pass the graph, that site's `site.json`,
and an output directory to the same `bakeoff.py score` command described above.

## Generate and check a city world

```sh
./gradlew runCityWorld -PcitySeed=12345 -PcityRadius=192 -PcityRun=seed-12345
```

Use a fresh run name. The task creates a world and writes its report under
`evidence/city-world/<run>/`. The report includes spawn and view coordinates, quality
checks and block hashes. You can copy the `world` folder into Minecraft 26.2's saves
directory with the mod installed.

New default Overworlds use a radius of 192 blocks and save the layout with the world.
Set the JVM property `moderncities.radius` at first world creation to choose another
radius, up to the production cap of 640. The benchmark accepts larger radii using the
same planner. To load a larger benchmark save in the client, add the JVM flag
`-Dmoderncities.verify.allowDesignedReplay=true`. To play the saved seed 4396 city
at radius 2,000 with the development client, run `./gradlew --offline runCityPlay`.
The task applies the flag and keeps a playable copy under `evidence/city-play/4396-2000`.
Pass `-PcityRun=<run>` to open a different completed benchmark in its own play copy.
For example, `./gradlew --offline runCityPlay -PcityRun=task26b-final-4396-640-forward` opens
the Task 26b city at radius 640.
See [STATUS.md](STATUS.md) for current progress, world audits, and remaining issues.
