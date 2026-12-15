# Current status

`STATUS.md` is the single source of truth for project progress. Repository cleanup reduced `evidence/` from 97 GB to 1.8 GB and removed legacy prototypes, validation/release dumps, superseded `docs/`, and old task artifacts while keeping `evidence/task27`, `evidence/task26b`, `evidence/task11/baseline/site.json`, and the latest city world/preview/screenshot/play runs. `./gradlew --offline build` passes.

Task 27 is a preview-only checkpoint for C (arterial frame, waterfront links, crossings, era districts). Seed 4396 at 640, 1,000, and 2,000 has 72.3%, 72.2%, and 20.8% eligible coverage; wet seed 12345 at 2,000 has 16.8%. Retained bridges number 3, 4, 1, and 1, all joined, with zero water errors and zero deleted length. [Task 27 previews](evidence/task27/index.html).

Large parcels remain stranded, parks plus natural land exceed 20% on three runs, and stubs, road-class split, and district bands remain open. Core continuity is 61.9%, 62.1%, 77.0%, and 58.7%. Separate JVMs agree on all four plan hashes; solo runtime budget is unverified.

Task 26b world generation is unchanged (640 audit passed city and strict blend repeatability; 2,000 indexed audit remains active without final hashes). [Task 26b evidence](evidence/task26b/index.html). Open the 640 world with `./gradlew --offline runCityPlay -PcityRun=task26b-final-4396-640-forward`.

Open deferrals & next task:
- Task 28: ground, water, and in-world checks of the framed network after review (planting gap, tall banks, bridge bank jogs, live weir behaviour).
- Task 29: startup (vanilla sampling/saving) and coastal sites with ocean kept; 640 cap remains and seed 4396 has no site at 3,000.
- Backlog: scale/era mix, C core through-streets, arterial-spacing validation, angled-block massing, grey slabs, crosswalk markings, steep grass steps, and mod compatibility.
