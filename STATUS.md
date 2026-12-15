# Current status

`STATUS.md` is the single source of truth for project progress. `./gradlew --offline build` passes on `26.2`.

Road-network & scale update (in-mod `GrownHistory` / `SeededSite` / `CityLayout`): raised `CityLayout.PRODUCTION_RADIUS_CAP` to `1024`; added `0.58R` ring arterial (`R>=900`), `COLLECTOR` grids/spines, multi-bearing/curved prewar blocks, tighter retail (`155×120 m`) & postwar loop fill, `StreetCleanup.clean`, and `SketchSite` mixed-dimension overlay homogenization.

Crossings & reach: `SeededSite` now lowers `substantial` parcel threshold to `0.005`, adds multi-bridge crossings (`420 m` spacing, `60°` bank angle, `140 m` max span), probes nearest-first dry landings (`20–68 m`), and reserves up to `2` central planned-river bridges (`180 m` clearance from channel bridges); `SketchNetwork` adds junction-snapping bridge approaches and wider component stitching.

Verification: `runCityPreview` (`R=1024`/`896`) places central river bridges across seeds `4396` (`352` streets, `12` bridges), `12345` (`337` streets, `9` bridges), and `2026` (`241` streets, `7` bridges). Candidate C 2 km bakeoff hits `71.81%` coverage (`10.65%` arterial / `28.88%` collector / `60.47%` local, `12.36%` dead ends, `265` blocks, `6` grains, `3/3` bridges, `0` water errors); `runCityWorld` (`final-4396-640`) passes 22/23 audits (`83` streets, `4` bridges; `17857` natural-bank-within-3-blocks failures remain).

Open deferrals & next task:
- Task 28: ground, water, and in-world checks (tall banks, bridge bank jogs, planting gap, live weir behaviour, 3D curb/crosswalk dressing).
- Task 29: startup (vanilla sampling/saving) and coastal sites with ocean kept (`seed 4396` has no site at `3,000`).
- Backlog: scale/era mix, C core through-streets, arterial-spacing validation, angled-block massing, grey slabs, steep grass steps, and mod compatibility.
