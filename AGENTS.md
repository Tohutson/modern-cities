# Modern Cities agent guidance

- Start with `git status` and read [STATUS.md](STATUS.md) and [README.md](README.md).
  Stop and report uncommitted work before editing. Follow the current task's scope.
- Use Java 25 and the Gradle wrapper. Keep generator decisions deterministic from the
  seed and settings. Keep commits small and buildable.
- Verify with `./gradlew --offline build` and check relevant changes in a fresh
  development run. Inspect plan images and walk generated worlds when the task calls for it.
- Preserve local files and saved worlds. Keep removals recoverable in Git, and get the
  owner's go-ahead before pushing, rewriting history, or changing remote branches.
- Track all project progress in [STATUS.md](STATUS.md) as the single source of truth; do not
  create separate progress or review logs under `docs/` or elsewhere. Update [STATUS.md](STATUS.md)
  in the final commit, keeping it to about 15 lines of current state with the last result,
  open decisions, and proposed next task.
- Keep repository history lean: only keep evidence or generated files when they are crucial
  checkpoints or baselines, prefer tracking results in [STATUS.md](STATUS.md), and do not commit
  or push large batches of generated files.
- Hand back in ten lines or fewer. Include commit hashes, what was kept and why,
  verification results, decisions you made, and any owner follow-up.
