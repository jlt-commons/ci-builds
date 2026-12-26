# Changelog

What changed in ci-builds, newest first. Each change goes under Unreleased
when it merges, and a tag moves that section under its version number.

## Unreleased

### Added

- `deps.json` lists the behind pins that are ready to bump now (`ready`), and what each library waits on (`blocked_by`). Pins on libraries listed under `untagged` in `fleet.json` read `untagged`, not behind. Libraries in a cycle with the dependent, or with a `bb.edn` that does not parse (`bb_unreadable`), never start a ready edge.
- `fleet:deps` reads each repository's root `bb.edn` as well, and every pin names its `file`.
- `jolt fleet:pins` classifies bare-sha git pins for the ripple migration.
- The bump sweep has a `pins` lane (`antq/pins`, "Pin git deps by tag"), run by hand with `lanes=pins`. `fleet:bump` reads a `LANES` env list (default `jolt,deps`).
- Ripple trigger: every hourly `deps` run plans the ready edges (`jolt fleet:ripple`, keys `ripple` and `hold` in `fleet.json`) and dispatches `bump` in ripple mode, with `RIPPLE=true`, for the repos whose plan changed. A ready bare-sha pin on a tag's commit gets the pins lane first, otherwise the deps lane runs, focused on the ready libraries in repos that are not also under `bump`. PR bodies gain a Ripple section. The committed `ripple` block is empty, so nothing dispatches yet. `deps` takes a `ripple-all` input to plan every repo.

### Changed

- The bump sweep runs yeesun as a standalone binary, v0.1.0, downloaded from its release and checked against a pinned sha256. The bump job no longer sets up Java or the Clojure CLI, and `fleet:bump` takes `YEESUN_BIN`, the binary's path, instead of `YEESUN_SHA`.
- The bump sweep runs yeesun 736c62d, which adds `--tag-bare-shas` for the pins lane (jlt-commons/yeesun#5).
- jolt-lang/time v0.0.20 → v0.0.21.
- The ripple pins-stall warning gives advice that fits its cause: delete `antq/pins` only when its pull request was closed unmerged, add the `bump review` ruleset when that is missing, and otherwise add the `:git/tag` by hand.
- `raylib-jolt-demo` and `raylib-ios-demo` join `projects` now that the jlt-commons-ci App is installed on them.
- `ripple` takes in 14 more dependents: aws-api-jolt, clj-to-ys, dodeca, glimmer-bui, glitter-core, graviton, jolt-kimi-plugin, jolt-metrics, jolt-nrepl-mcp, lev, overseer, slipstream, uikit-demo and upbge-jolt.

### Fixed

- The canary issue names the failing projects again when only one jolt version was tested. It said just "jolt 0.8.37 / fan-out", because the report missed `results.json` when a single artifact was unpacked without its own directory (#39).
- A Maven 429 or 5xx reported by jolt's own dependency resolver reads as infra, as the Clojure CLI's already did. It was filed as a jolt failure for ensemble on 2026-12-21 (#39).
- A job GitHub never found a runner for reads as infra, "no runner was free", and no longer as a jolt failure. It happens to the macOS jobs of raygui-jlt and glitter-uikit (#39).

## 0.2.0 (2026-12-09)

### Added

- The bump sweep opens the Jolt pin in its own pull request, "Bump Jolt to
  x.y.z" from `antq/jolt`. Library bumps stay in "Bump Jolt deps" from
  `antq/bump` and still wait for a reviewer (#30).
- `automerge.yml` runs every 30 minutes and merges an `antq/jolt` pull request
  in repos with `"automerge": true` under `bump` in `fleet.json`. It merges
  only when the bot opened the PR and made every commit, the canary passed the
  version for that repo, CI on the changed workflow passed, and every changed
  line differs from the old one only in the Jolt version. Anything else stays
  open for a person, with the reason in the run log (#30).
- `jolt fleet:automerge <repo>` and `jolt fleet:bump-repos --automerge`.

### Changed

- `jolt fleet:bump <repo>` prints one JSON line per branch, `antq/jolt` first,
  where it used to print one line per repo.
- All 11 bump repos are opted into automerge, raygui-jlt first. Each repo's
  `bump review` ruleset lets the jlt-commons-ci App bypass it for pull requests
  only. ebb's review rule moved out of `main-branch-rules` into its own
  `bump review` ruleset for this, so the App can't force-push or delete there.

## 0.1.0 (2026-12-06)

The first tagged release. It covers what the repo had grown into by then:

- `fanout.yml` dispatches every `fleet.json` project's own CI at one jolt
  version and works out a result per project.
- `canary.yml` runs the fleet against the latest jolt release and the nightly
  every 15 minutes, and keeps one issue open while jolt breaks something.
- The fleet dashboard at https://jlt-commons.github.io/fleet/, fed by
  `status.json`, `history.json` and the dependency graph in `deps.json` on the
  `status` branch.
- The daily bump sweep (`bump.yml`), which runs yeesun over all 11 opted-in
  repos and opens a reviewed pull request per repo. Since #27 the canary also
  starts it as soon as a new jolt release passes. Since #28 it uses jolt-crypto
  0.6.0 and http-client 0.1.13.
- `site.yml`, the reusable docs-site build for docs-engine projects.
