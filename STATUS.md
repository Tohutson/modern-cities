# Current status

`STATUS.md` is the single source of truth for project progress. `./gradlew --offline build` passes on `26.2`.

Code cleanup & structure: reduced `src/` Java by `26.3%` (`10,198 → 7,516` lines) and total Java including `tools/bakeoff/java/` by `25.2%` (`12,988 → 9,715` lines) via four small commits while keeping `CityLayout` v7 wire format (`DESIGNED_VERSION=7`) and Candidate C output unchanged. Retired dead/A-B-only files (`FrameAndFill`, `FieldGuided`, `SurfaceGrades`, `CityPlanner`, `BlockPlanner`, `PlanImage`), removed legacy v2–v6/`clipsUnderground()` branches across `CityLayout`/`CityWorld`/`CityGround`/`CityPlanting`/`StructureManagerMixin`, removed dead `VanillaTerrain.exactDisk`/`ReliefGround.Conflict`/`LandLinks(1)`, unified `CityWorldAudit` inspection loops, and deduplicated `StreetPlacement`/`StreetCleanup` parallel overlap, `SketchNetwork` approach/target helpers, `SketchSite` init/parcel lookup, `GrownHistory` ray sweep, and `ReliefSurface`/`ReliefGround` Chamfer sweeps.

Verification (post-cleanup): `exportBakeoffCandidate -PbakeoffCandidate=C` is JSON-identical to baseline (`959` edges, `2.919s` vs `2.991s`); `runCityPreview` (`cleanup-verify-4396`) matches `final-4396` SHA-256 bit-for-bit on `R=640` (`83` streets, `4` bridges, `6322ff22...`, network `0.390s`) and `R=1024` (`352` streets, `12` bridges, `a3361e61...`, network `0.590s`); `runCityWorld` (`cleanup-verify-world-192`, `R=192`, `0` bridges) passes 21/22 active audits (`1800` pre-existing `natural bank meets water within three blocks` failures). Prior bakeoff baseline: Candidate C 2 km hits `71.81%` coverage (`10.65%` A / `28.88%` C / `60.47%` L, `12.36%` dead ends, `265` blocks, `6` grains, `3/3` bridges, `0` water errors).

Open decisions & deferrals:
- `tools/scale-review/` still references deleted `CityPlanner`/`PlanImage`; `README.md` still mentions A/B candidates in `exportBakeoffCandidate`.
- Task 28: ground, water, and in-world checks (tall banks, bridge bank jogs, planting gap, live weir behaviour, 3D curb/crosswalk dressing; `CityLayout.dressing` kept zero-padded for v7 SHA-256 compatibility).
- Task 29: startup (vanilla sampling/saving) and coastal sites with ocean kept (`seed 4396` has no site at `3,000`).
- Next proposed task: unify `DesignedCity` to a single `repair=true` plan (halving network + height planning time) and make `SeededSite` GeoJSON lazy, or proceed to Task 28 bank/water fixes.
