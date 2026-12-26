# ci-builds

Fleet CI for [jlt-commons](https://github.com/jlt-commons): build every project
against the jolt versions that matter, and show the result on one dashboard at
<https://jlt-commons.github.io/fleet/>.

What changed between versions is in [CHANGELOG.md](CHANGELOG.md).

## Why

Each project pins the jolt it builds against. When a new jolt ships, the
question worth answering is not "does my project still build" but "does
anything in the fleet break", and answering it one repository at a time is how
you find out days late.

jolt v0.8.0 is the case that prompted this. It published on 2026-09-01 and
reversed `jolt.ffi/write`'s last two arguments
([jolt-lang/jolt#802](https://github.com/jolt-lang/jolt/pull/802)). Both
spellings are plain integers, so an older or newer runtime than the code
expects writes to the wrong address and reports nothing. Two projects were
floating to `latest` at the time and silently moved onto it.

## What it does

Nothing here builds a project. Every project's own `ci.yml` already knows how
to build it, and each accepts a `jolt-version` dispatch input that overrides its
pinned `JOLT_VERSION` for a single run. `fan-out` dispatches those workflows
with the version under test, waits for them, and works out one result per
project. `canary` runs `fan-out` on a schedule against the versions worth
watching, writes the results to the dashboard's data and keeps one issue open
while jolt breaks something.

`bump` and `automerge` are the parts that write to other repositories. `bump`
opens pull requests that update a project's dependencies and never merges one.
`automerge` merges only the pull requests that move nothing but the Jolt pin,
in projects that opted in, once their CI has passed.

Reusing each project's real gate matters. `raygui-jlt` needs raylib natives,
`glitter-uikit` needs AppKit and GTK4, `glitter-gl` needs a GL context under
Xvfb. `raylib-ios` is the odd one: its real target is a phone, which no runner
can be, so what it contributes here is its pure scene namespaces run under jolt
on Linux. That still catches a jolt divergence, which is what this is for. A
central rebuild of all that would rot, and would test something other than what
a contributor hits.

The tools are plain Clojure in `src/fleet/`, run by jolt as `jolt <task>`. The
only shell script left is `scripts/setup-app.sh`. The project list is
`fleet.json`: a `projects` array, plus an `excluded` map of repositories that
are deliberately not in it, each with its reason.

### fan-out

`fan-out` takes one version, blank meaning jolt's latest release. It dispatches
every project's `ci.yml` with `-f jolt-version=X`, polls until each run ends,
and then checks which jolt each run really used. That check reads the
`jolt --version` line in each job's log. A release must match the version
asked for. A nightly reports a version like `0.8.27-241-gdd3c4a4b`, and its
`-g` commit must be a prefix of the `vnightly` tag's commit. A run that went
green on some other jolt is a mismatch, never a pass.

Each project ends in one of these:

| result | meaning |
|---|---|
| pass | the run succeeded and a job installed the requested jolt |
| fail | the run failed for any other reason, and the failed step is recorded |
| infra | not about jolt: jolt could not be installed, a dependency could not be downloaded, no runner was free for a job, or a green run's logs could not be read |
| timed-out | the run did not finish before the deadline |
| dispatch-failed | GitHub refused the dispatch, and the first line of its error is kept |
| mismatch | the run succeeded but never ran the requested jolt |
| not-run | GitHub skipped the run, or it was cancelled, never started or waited on a person |

Polling stops at a 45-minute wall-clock deadline. The results go up as a
`results-<version>` artifact. A manual run of the `fan-out` workflow also adds
its result to the dashboard's history through `publish-adhoc`, and leaves the
grid's nightly cells alone.

Dispatch-failed, cancelled and unreadable runs say nothing about jolt, so they
count as "could not run" and never as a pass or a recovery.

### canary

`canary` ticks every 15 minutes, at minutes 7, 22, 37 and 52. The odd minutes
keep it away from the quarter hours, where GitHub's scheduler is busiest and
most likely to delay or drop a run. Each tick works out a version set, which is
jolt's latest release plus the nightly when the nightly qualifies:

- The nightly is jolt's rolling `vnightly` prerelease, published since
  [jolt-lang/jolt#824](https://github.com/jolt-lang/jolt/pull/824). It is
  dropped when it is older than `vars.NIGHTLY_MAX_AGE_HOURS` (default `48`),
  because jolt publishes it only after its own downstream-library checks pass.
  A lagging library withholds the new artifact while the previous `vnightly`
  stays up and installs perfectly, so a green nightly row could mean "main is
  healthy" or "main broke on Tuesday and this is Tuesday's binary".
- It is also dropped when it is the same commit as the release. jolt tags
  `vnightly` at whatever main was when the job ran, which is often the release
  tag itself, and one build should not show up as two answers. The canary
  compares the tags' commits at run time.

What each project pins is not a row. It is read from the project's own latest
push run on its default branch and shown as the "Own pin" column.

Three gates decide whether a tick tests anything:

- The interval: `vars.CANARY_INTERVAL_HOURS`, default `0`, which means no gate.
  A cron cannot be a variable, since GitHub requires a literal, so the schedule
  ticks and this decides how often a tick may do work. It is measured from the
  last run that built something.
- The green cache: a version set that already passed is not retested. The
  Actions cache holds it, so nothing is committed back. The nightly's
  `published_at` is part of the key. The literal string `nightly` is the same
  today as yesterday, so without it the first green would cache a key every
  later run recomputes.
- The retry backoff: a set that did not pass is tried once per window,
  `vars.CANARY_RETRY_HOURS` (default `6`). A new version set has a new key and
  runs on the next tick, while a known-bad one does not dispatch every project
  every 15 minutes.

A manual dispatch skips all three.

The legs run one version at a time. Each leg dispatches every project's `ci.yml`
on its default branch, and two legs in flight together would dispatch the same
project twice within seconds, which cancels the earlier run in any project whose
concurrency group cancels in progress.

Two more things happen on every tick, including a gated one. The `status` job
merges the results into the dashboard's data, so the pin column keeps up with
each project's own CI while jolt stands still. It commits only when the content
changed or the last commit is 6 hours old, a heartbeat of about 4 commits a day
that keeps `generated_at` moving, so the dashboard's staleness banner fires only
when the canary has really stopped. The `report` job opens, updates or closes the
single issue titled "canary: jolt breaks the fleet". It opens when a project
fails, mismatches or times out on a version, and closes itself with a recovery
comment once a later run passes, so an open issue means "broken right now" and
not "broke once". When every problem is infra, the issue says so and names the
failed step. Infra covers jolt that could not be installed, a dependency that
could not be downloaded, a job no runner picked up (GitHub is often short of
macOS ones), a run that could not start (dispatch failed or cancelled) and logs that could not be read. None of those is a finding about
jolt.

The tools run on their own jolt, `vars.TOOLS_JOLT_VERSION` (default `0.8.28`),
pinned in the workflows and never the jolt under test. A release published
overnight must not change the thing that measures releases.

### bump

`bump` runs daily at 05:23 UTC and opens up to two pull requests per opted-in
project with newer dependency versions. The Jolt pin gets its own pull request,
"Bump Jolt to <version>" from `antq/jolt`, and everything else goes in "Bump
Jolt deps" from `antq/bump`. Keeping them apart lets the Jolt one merge by
itself (see automerge below) while library bumps still wait for a reviewer. It runs [yeesun](https://github.com/jlt-commons/yeesun),
jlt-commons' fork of antq, in `--jolt` mode to report what is outdated and to
rewrite the files. The workflow downloads the yeesun release named by `YEESUN_VERSION`, a
standalone binary, and checks it against `YEESUN_SHA256`.

The canary also starts it early. When a canary run finds that at least one
project passed the newest jolt release, its `bump-trigger` job dispatches
`bump` with `dry-run` unticked, so the pull requests open within minutes of the
release passing rather than at the next 05:23. It does that once per release,
because every sweep pushes `antq/bump` again and the review rule dismisses
approvals on push. Projects that pass the release later get their pull request
from the daily run.

Projects opt in under `bump` in `fleet.json`, each with the logins to request
as reviewers:

```json
"bump": {"glitter": {"reviewers": ["some-login"]}}
```

There is no default reviewer. A project with missing, empty or blank
`reviewers` is skipped and the run says why.

GitHub refuses a review request outright if any one login can't review the
repository, which happens when someone has only read access. The sweep then
asks each reviewer separately, so the others still get the request, and the
run's reason names the logins that were refused. An approval only counts
toward the ruleset when it comes from someone with write access, so give every
listed reviewer at least write. The file ships as `"bump": {}`,
which makes the whole sweep a no-op.

A project is skipped, with a reason, when:

- it is archived.
- its default branch has no ruleset that requires at least one approving
  review and re-requires it after a push, by dismissing stale reviews or by
  requiring approval of the last push. The bot pushes to `antq/bump` and asks
  the reviewers again each time it refreshes the pull request, so without that
  rule an earlier approval would carry over to code nobody read.
- `antq/bump` has commits from anyone but the bot, or its last pull request
  was closed without merging. Deleting the branch re-enables the project.
- yeesun found something to bump but couldn't rewrite any of it. The reason
  names each pin, with its file and versions, so it can be updated by hand.

It fails, rather than skips, when `antq/bump` exists but GitHub can't compare it
with the default branch.

Otherwise the sweep clones the project and runs yeesun, once per branch, then
checks which files were really rewritten. It commits as the App bot, pushes with
`--force-with-lease`, and opens the pull request or refreshes the one that is
open. The skip rules above apply to each branch on its own. The Jolt runtime pin
moves only when the canary's latest cell for the project passed at that Jolt
version. If it didn't, there is no `antq/jolt` pull request and the run's reason
for that branch says why.

The body lists what was bumped and in which file, what yeesun couldn't rewrite,
what Jolt mode held back, and what couldn't be checked. It also says that green
CI is not approval.

In Jolt mode yeesun only rewrites `jolt-lang/jolt` pins in workflows (a
`jlt-commons/setup-jolt` `version:` input or a `JOLT_VERSION`-style `env:` pin)
and git deps pinned by tag and sha in `deps.edn` and `bb.edn`. Git deps pinned
by sha alone, Maven deps and action refs are listed under "Not bumped" and left
alone.

Run by hand from the Actions tab, `bump` takes three inputs: `repos`, where blank
means every opted-in project, `dry-run`, which defaults to true, and `lanes`,
a comma list of `jolt`, `deps` and `pins` that defaults to `jolt,deps`. A hand
run therefore changes nothing until `dry-run` is unticked. Scheduled runs always
write, and always run the default lanes.

#### The pins lane

The third lane, `pins`, is off by default. It runs only when a hand run sets
`lanes=pins` (or `lanes=jolt,deps,pins`), and the schedule never starts it.
It opens "Pin git deps by tag" from `antq/pins`. The change adds `:git/tag` to
git deps in `deps.edn` and `bb.edn` that pin a sha alone, so each pin keeps its
sha and no dependency moves. It is the same data `fleet:pins` reports under
"Bare-sha pins" below, and it covers the pins that command calls class a.

The sweep never merges this pull request. If someone pushes to `antq/pins`
(Update branch counts), the sweep stops refreshing it, and if the pull request
is closed without merging the repo's pins lane stays off until the branch is
deleted. The run is skipped, with a reason, when a pin that yeesun could have
tagged still has no tag after the rewrite. The lane needs a yeesun that
understands `--tag-bare-shas`, which every release has.

The write token comes from the jlt-commons-ci App and is scoped to the one
project being swept. A second, read-only token fetches dependencies. yeesun
reads the target's files and never loads its code, and child processes don't see
either token except for the one header a step needs. The App needs Contents,
Pull requests and Workflows write. After a permission is added in the App's
settings, the jlt-commons installation still has to accept it (org settings,
Installed GitHub Apps, jlt-commons-ci, Review request). Until then the "Mint
the write token" step fails with `422 The permissions requested are not granted
to this installation`.

To opt a project in:

1. Add a branch ruleset on its default branch: require a pull request before
   merging, 1 approval, and "Dismiss stale pull request approvals when new
   commits are pushed". Put only the Repository admin role on the bypass list,
   never the App. Check it with
   `gh api repos/jlt-commons/<repo>/rules/branches/main`, which should list a
   `pull_request` rule.
2. Make sure the repository is on the App installation's selected
   repositories (see Adding a project).
3. Add it under `bump` in `fleet.json` with its reviewers.
4. Run `bump` by hand with `repos=<repo>` and `dry-run` ticked, and read the
   diff and pull request body in the `Bump <repo>` step's log. Then run it
   again with `dry-run` unticked, or leave it to the schedule.

Once a bump pull request is merged, `antq/bump` can stay. Its last pull request
was merged and it holds only bot commits, so the next sweep reuses it.

`YEESUN_VERSION` and `YEESUN_SHA256` in `bump.yml` pin the yeesun release. To
take a newer one, release it in jlt-commons/yeesun, set `YEESUN_VERSION` to the
tag and `YEESUN_SHA256` to the hash in the release's
`yeesun-<version>-x86_64-linux.tar.gz.sha256`, and dry-run one project before
merging that.

Locally, `jolt fleet:bump-repos` prints the repos to sweep (env `FLEET_JSON`,
`REPOS`), `jolt fleet:bump <repo>` runs one and prints a JSON line per branch
(env `LANES`, a comma list of `jolt`, `deps` and `pins`, default `jolt,deps`;
a blank name or an unknown lane is a usage error; with `RIPPLE=true` it runs
only the lane ripple plans from the `DEPS_JSON` file, and `LANES` is ignored),
`jolt fleet:ripple --new FILE [--old FILE] [--all]` prints the repos whose
ripple plan changed, and `jolt fleet:bump-trigger`
says whether the canary would start the sweep (env `STATUS_JSON`, `LATEST`).
`jolt tasks` lists the
environment each one reads.

### ripple

`ripple` turns a new library tag into bump pull requests in the projects that
depend on it. Every hourly `deps` run works out which ready edges it can act on
(ready is defined under "Dependency graph" below), compares that plan with the
one for the previous `deps.json`, and dispatches `bump` in ripple mode for the
repos whose entry changed. Two keys in `fleet.json` control it:

```json
"ripple": {"docs-engine": {"reviewers": ["burinc", "yogthos"]}},
"hold": ["jlt-commons/writ"]
```

`ripple` lists the dependents that take part, with reviewers checked the same
way as under `bump`. `hold` lists libraries by `owner/repo`, matched without
regard to case, that ripple leaves alone in both directions: nothing is
proposed for their dependents, and nothing for the held library itself. An
empty `ripple` block is the off switch, since then nothing is dispatched.

Each repo in the plan either gets a lane or a skip reason. The reasons are
`held`, `not opted in`, `jolt-lang dependent (P5)` for dependents outside
jlt-commons, and `bare sha between tags` for a pin that sits on a bare sha
between two tags. A repo with a ready bare-sha pin on a tag's commit gets the
pins lane first, and its deps run waits until that pull request has merged.
Otherwise it gets the deps lane. That lane runs with `--focus` on the ready
libraries only in a repo that is not also under `bump`. A repo in both blocks
gets the plain deps lane, so ripple and the daily sweep don't fight over the
contents of `antq/bump`. Ripple never merges anything, and the pull requests
keep the reviewers from the `ripple` block. The body gains a Ripple section,
and a focused run adds a Not in this ripple run section.

A ripple run and the daily sweep can overlap on the same repo's `antq/bump`.
The push uses `--force-with-lease` against the head it read at the start, so
the losing run fails loudly. For a repo in both blocks the sweep and ripple
both run the plain deps lane, so they push the same content, and two ripple
runs on one repo both plan from the current `deps.json`. If a dispatched ripple run fails or is lost, a hand run of `deps`
with `ripple-all` ticked re-plans every repo.

Run `deps` by hand with `ripple-all` ticked to plan every repo rather than only
the ones whose entry changed, which is how a newly opted-in repo gets its first
pull request.

A missing or unreadable previous `deps.json` makes a run plan every repo once.

A repo that only ripple touches can get stuck on the pins lane. Its pins pull
request may have been closed, the repo may lack the `bump review` ruleset, or
yeesun may be unable to tag the pin. Whatever the cause, the plan keeps choosing
the pins lane and the repo's deps edges wait. The run log warns when this
happens, and its advice depends on the cause. For a closed pull request it says
to delete the `antq/pins` branch, and for a missing ruleset it points at step 1
of the opt-in above. Adding the `:git/tag` by hand always works.

### automerge

`automerge` runs every 30 minutes and merges the `antq/jolt` pull request of
each project whose `fleet.json` entry sets `automerge`:

```json
"bump": {"glitter": {"reviewers": ["some-login"], "automerge": true}}
```

Green CI isn't enough on its own. An older yeesun once dropped lines from
workflow files while moving the pin, among them an `exit 1` in docs-engine,
and a dropped `exit 1` can turn a failing CI green. So `fleet:automerge` merges
only when all of these hold, and otherwise leaves the pull request open with
the reason in the log:

- The pull request was opened by the App bot from `antq/jolt` in the same
  repository against the default branch, isn't a draft, and the bot both
  authored and committed every commit on it.
- Its body carries the automerge marker. The sweep leaves the marker out when a
  Jolt pin couldn't be rewritten, so a partial bump always goes to a person.
- The canary passed the version in its title for this project.
- Every changed file is a modified file under `.github/workflows/`. Within each
  change, every removed line has an added line in the same place that differs
  only in `x.y.z` version numbers, moved to exactly that version. A dropped or
  moved line, a stripped trailing space or carriage return, or a version such
  as `0.8.32-rc1` stops it. The check can't tell a Jolt version from any other
  `x.y.z`, so it relies on the sweep running yeesun with
  `--focus=jolt-lang/jolt`.
- The head commit and the pull request's last update are at least 10 minutes
  old, every Actions workflow run on the head commit finished as success,
  skipped or neutral, and at least one of the changed workflow files ran and
  succeeded. A run of some other workflow doesn't count. If no changed
  workflow has run after 2 hours, it gives up and leaves the PR to a person.

The merge is a squash pinned to the head commit it checked, so a push in
between makes GitHub refuse it. Afterwards it deletes `antq/jolt`.

Merging past the review rule needs the App on the bypass list of the project's
`bump review` ruleset, set to "For pull requests only". That reverses step 1 of
the opt-in above, and only projects with `automerge` should get it. Without it
GitHub refuses the merge and the run reports `blocked`. The token needs
Contents, Pull requests and Workflows write and Actions read, all of which the
App already has.

To switch a project on:

1. Add the jlt-commons-ci App to the `bump review` ruleset's bypass list, "For
   pull requests only". Keep the review rule in a ruleset of its own, as every
   fleet repo now does, because a bypass on a ruleset that also blocks
   force-push and deletion would lift those too.
2. Set `"automerge": true` on its `bump` entry.
3. Once an `antq/jolt` pull request is open, run `automerge` by hand with
   `repos=<repo>` and `dry-run` ticked. The log should say `would merge`.

Run by hand, `automerge` takes `repos` and `dry-run` like `bump`, and scheduled
runs always merge. Locally, `jolt fleet:bump-repos --automerge` lists the
opted-in projects and `jolt fleet:automerge <repo>` checks one (env
`GH_TOKEN`, `BOT_LOGIN`, `STATUS_JSON`, optional `DRY_RUN`).

## Dependency graph

`fleet:deps` maps which library pins which across every public jlt-commons and
jolt-lang repository, so that when a library gets a new tag you can see
everything that has to follow it. The `deps` workflow runs it hourly and
commits `deps.json` to the `status` branch, beside `status.json`. The page at
<https://jlt-commons.github.io/fleet/deps.html> reads it.

It reads each repository's root `deps.edn` and `bb.edn`, its tags and its
default branch head through GraphQL, one query per 25 repositories. Each pin
names the `file` it came from. Every git coordinate that names a repository
in either organization becomes an edge from the dependency to the dependent.
It resolves by `:git/url` first, then by an `io.github.OWNER/NAME` or
`com.github.OWNER/NAME` symbol. `:local/root` (dev overrides, subprojects) and
`:mvn/version` coordinates are not edges, and neither is anything in a private
or archived repository.

Each pin is one of:

| state | meaning |
|---|---|
| current | the latest semver tag, its commit, the default branch head, or a commit that contains the latest tag |
| behind | an older tag, or a commit the latest tag is not in; for an untagged library not listed under `untagged`, anything but the head |
| untagged | a commit other than the head of a library that has no tags and is listed under `untagged` in `fleet.json` |
| unknown | a `:git/ref`, a tag the library does not have, or a commit that could not be compared |

A bare sha on a tagged library that matches no tag and is not the head is
checked with GitHub's compare API, since it may sit after the last release.

For each library, `deps.json` also carries the order to retag its dependents.
If B pins A and C pins B, a new A means B moves its pin and retags, then C
moves its pin to the new B and retags. Libraries are grouped in waves: every
library in a wave pins only the changed library or libraries from earlier
waves, so a wave can be released together. A library that pins two libraries
from the graph waits for the later one. Libraries caught in a dependency cycle
cannot be ordered and are listed separately.

`deps.json` also says which behind pins can be bumped now. The rule: a behind
pin from library L into dependent D is ready when L itself has no behind or
unknown pins. The top-level `ready` array holds one entry per such edge,
`{from, to, latest: {tag, sha}, pins}`, sorted by `from` and `to`. `latest` is
the tag to move to, and `pins` holds only the behind pins on that edge. A
library with no tag, or whose `deps.edn` doesn't parse, is never the `from` of
a ready edge. Libraries in a dependency cycle with the dependent, and
libraries whose `deps.edn` or `bb.edn` does not parse, are never the `from` of
a ready edge. Nothing about waves is stored, so the list is worked out fresh on
each run. Each library's `blocked_by` is the sorted list of ids it pins with at
least one behind or unknown pin, which is what it waits on before its own
dependents can move.

```
GH_TOKEN=$(gh auth token) jolt fleet:deps --out deps.json
```

### Bare-sha pins

A pin is bare when it has a `:git/sha` and neither a `:git/tag` nor a
`:git/ref`. `fleet:pins` reads a `deps.json` and sorts every bare pin into one
of four classes:

| class | meaning |
|---|---|
| a | the sha is the commit of a tag, so the tag can be added (the row's `tag`) |
| b | the library has tags, but the sha sits between releases |
| c | the library has no tags |
| c-accepted | like c, and `fleet.json` lists the library under `untagged` |

```
jolt fleet:pins --in deps.json
```

It prints a JSON array on stdout, one object per pin with `dependent`,
`library`, `dep`, `path`, `sha`, `class` and `tag` (null unless the class is a),
sorted by dependent, library and path. By default it keeps the dependents under
`jlt-commons`. `--org ORG` picks another organization and `--all` keeps every
dependent, and the two can't be combined. The library list comes from `FLEET_JSON`
(default `fleet.json`). The exit code is 0 on success, 2 for bad arguments and 1
when a file can't be read.

A library that will never have releases goes under `untagged` in `fleet.json`,
as a map from `org/name` to the reason:

```json
"untagged": {"jlt-commons/example": "tracks main, never released"}
```

Its pins then report as `c-accepted` instead of `c`. If `untagged` is present but isn't an object, `fleet:pins` fails.

### deps.json

The file is meant to be read by tools as well as the page. It is published
at <https://jlt-commons.github.io/fleet/deps.json> (the site copies it from
the `status` branch hourly) and at
`https://raw.githubusercontent.com/jlt-commons/ci-builds/status/deps.json`.
Schema 1:

| field | meaning |
|---|---|
| `generated_at` | when the graph was collected |
| `libraries[].id` | `org/name` |
| `libraries[].git_url`, `default_branch` | where to clone it and which branch to change |
| `libraries[].latest` | `{tag, sha}`: the highest semver tag and its commit, or `tag: null` and the default branch head |
| `libraries[].upstream` | every library it depends on, transitively |
| `libraries[].waves` | the retag order after it gets a new tag: a list of waves, each a list of ids |
| `libraries[].cycle` | libraries in a dependency cycle with it, left out of `waves` |
| `libraries[].bb_unreadable` | true when its `bb.edn` exists and does not parse, so its bb.edn pins were not read |
| `libraries[].blocked_by` | the ids it pins with at least one behind or unknown pin, sorted |
| `edges[].from`, `to` | `from` is the dependency, `to` the library whose deps.edn or bb.edn pins it |
| `edges[].state` | the worst state among its pins |
| `edges[].pins[]` | one per coordinate: `dep` (the symbol), `path` (the keys to the map holding it, e.g. `["aliases","test","extra-deps"]`), `tag`, `sha`, `ref`, `resolved` (the tag a bare sha matches), `state` and `file` (`deps.edn` or `bb.edn`) |
| `ready[]` | `{from, to, latest, pins}`: a behind edge whose `from` library has nothing behind or unknown itself |

To roll a release of A through the graph: for each wave in A's `waves`, and
each library L in it, take the edges with `to` = L whose `from` is A or a
library from an earlier wave, rewrite each pin's `:git/tag` and `:git/sha` at
its `path` to that library's new tag, and tag L. A wave's libraries are
independent of each other.

## Dashboard

<https://jlt-commons.github.io/fleet/> has one row per project and three
columns:

| column | what it shows |
|---|---|
| Own pin | the project's latest push run on its default branch, with the version its `ci.yml` pins |
| Latest release | the project built against jolt's newest release |
| Nightly | the project built against `vnightly`, when the canary tested one |

A cell is one of the results in the fan-out table, shown as "pass", "fail at
<step>", "could not run: infra", "timed out", "dispatch failed", "ran on the
wrong jolt" or "not tested yet". Each links to its run, and a row expands to the
last runs in each column, ad-hoc fan-outs included. The header says which
release is latest, which nightly commit was tested and how old it is, and when
the data was generated. After 12 hours without an update the page warns that the
canary may have stopped. Below the grid, "Not in the fleet yet" lists the
organization's repositories that no run covers, each with a reason: excluded,
no `ci.yml`, no `jolt-version` input, or ready but not yet in `fleet.json`.

The data lives on this repository's orphan `status` branch as `status.json` and
`history.json`, both schema 1. The page fetches them from
`https://raw.githubusercontent.com/jlt-commons/ci-builds/status/status.json` and
`.../history.json`. That host sends `Access-Control-Allow-Origin: *` and caches
for 300 seconds, so the page can lag the branch by up to five minutes. The page
source is in
[jlt-commons.github.io](https://github.com/jlt-commons/jlt-commons.github.io),
not here.

## Using it

To try a candidate jolt across everything, go to Actions, then fan-out, then Run
workflow, and give it a version (blank means jolt's latest release, `nightly` means
`vnightly`). Nothing is committed to any project. Each one builds at its own
HEAD with the version you named, and the result goes into the dashboard's
history.

```
gh workflow run fanout.yml --repo jlt-commons/ci-builds -f jolt-version=nightly
```

To try one project, dispatch that project's own `ci.yml` with the
`jolt-version` input. It is the same mechanism for one repository.

To run the canary now, dispatch `canary`, optionally with a version. A manual
dispatch skips the gates.

To adopt a new jolt, run `fan-out` against it, then, when green, move each
project's `JOLT_VERSION` pin in one reviewed commit per repository. Moving a
pin is the cutover commit for a breaking jolt change, which is the point of
pinning rather than floating. For projects opted into `bump`, the sweep opens
that commit as a pull request once the canary has passed the project at the new
jolt, and a reviewer merges it.

## Adding a project

1. Give its `ci.yml` a `workflow_dispatch` input named `jolt-version` and a
   workflow-level `JOLT_VERSION` pin that reads it (see below). A project whose
   CI never touches jolt would report a green here that means nothing, which is
   worse than being absent.
2. Add the repository to the jlt-commons-ci App installation. The App is scoped
   to selected repositories, and the token the fan-out mints reaches only
   those. A project outside the installation fails at dispatch with a 404 that
   reads like a missing workflow. This is a settings change, at
   `https://github.com/organizations/jlt-commons/settings/installations`, and
   no API call in this repository can do it.
3. Add its name to `projects` in `fleet.json`.
4. Run one fan-out and confirm the project dispatches and reports.

Until step 3, the dashboard lists the repository under "Not in the fleet yet"
with the reason it is not covered.

## The pin convention

Every project carries a workflow-level pin:

```yaml
env:
  JOLT_VERSION: ${{ inputs.jolt-version || '0.8.1' }}
```

A floating `latest` lets a release published overnight turn CI red on a tree
nobody touched, which is the same reason clj-kondo, clojure-lsp and babashka
are pinned in those workflows.

The shared docs-site workflow (`.github/workflows/site.yml`) follows the same
convention. It takes a `jolt-version` input that defaults to a fixed release
(`0.8.19` at the time of writing), so every project's site builds with the
same jolt until that default is moved here in one reviewed commit. A project
can still pass `jolt-version` to try another release on its own site.

Note what `:jolt/min-version` in a project's `deps.edn` does **not** do. jolt
honours that key only from
[#804](https://github.com/jolt-lang/jolt/pull/804), which is the direct child
of #802, so every runtime old enough to have the old `ffi/write` order is also
too old to read the key and ignores it. Measured against the released v0.7.29
with a `0.8.0` floor present: it ran rather than refusing, dropped two test
namespaces, and still reported zero failures on half the suite. The pin here is
what actually selects the runtime; the floor is for the next break, and to
state the requirement for consumers. See
[jolt-lang/jolt#811](https://github.com/jolt-lang/jolt/issues/811).

## Authentication

Runs authenticate as the **jlt-commons-ci** GitHub App, not a personal access
token. The App is owned by the organization, mints a token that lives one hour
and reaches only the repositories the App is installed on, and is what lets someone trigger a fleet
build without borrowing another person's identity. A PAT would attribute every
dispatched run to whoever created it and would die with their access.

`APP_ID` and `APP_PRIVATE_KEY` are repository secrets here. Repository rather
than organization secrets because this is a free organization, where org
secrets cover public repositories only, and because the credential's blast
radius should be the one repository that needs it.

## Working on it

```
jolt test           # run the suite, exit 1 on any failure
jolt tasks          # list every task with its doc
jolt nrepl-server   # a REPL for editors, writes .nrepl-port
```

The tasks are in `deps.edn`: `test`, and the `fleet:` tools the workflows call
(`fleet:own-pin`, `fleet:uncovered`, `fleet:status`, `fleet:refresh`,
`fleet:publish`, `fleet:fanout`, `fleet:plan`, `fleet:report`, `fleet:deps`,
`fleet:deps-publish`, `fleet:bump-repos`, `fleet:bump`, `fleet:ripple`, `fleet:bump-trigger`, `fleet:automerge`). The prefix keeps
them clear of jolt's own subcommands. Code is in `src/fleet/` and tests in
`test/fleet/`. The ones that touch GitHub take `GH_TOKEN` from the environment,
and the network sits behind injected functions, so the suite runs offline.

Two jolts are involved. The tools run on the tool jolt, pinned as
`TOOLS_JOLT_VERSION` in each workflow, with `vars.TOOLS_JOLT_VERSION` as an
override. The jolt under test is only ever a `jolt-version` input to a project's
`ci.yml`. Locally, whatever `jolt` is on your path runs the tools, so a new
release can change the tools' behavior on your machine before it does in CI.

## Known gaps

- The cron runs less often than it says. GitHub ran the old hourly cron
  only 3 to 4 times a day between 2026-11-10 and 2026-11-19. That is why the
  canary ticks every 15 minutes, and the real rate under the new schedule is
  still unmeasured. Check it a week after this merges, from the run history of
  `canary`, and move the schedule again if ticks still go missing.
- The canary polls rather than being told. Jolt publishes a release every
  few days, plus a nightly, and a poll notices within a tick or two at best. A
  `repository_dispatch` step in jolt's release workflow would make it
  immediate. That is a request to jolt's maintainer, since jolt is a different
  organization where we are read-only.
- A repository without a `jolt-version` input cannot join. It is listed as
  "Not in the fleet yet" until its `ci.yml` takes one.
- A stale nightly drops the nightly row. Past 48 hours the canary stops
  testing it, which also means an open issue about a nightly failure can close
  as recovered while the project is still broken on main.
- A permanently unreadable project keeps its last cell. When a collector
  cannot read a project, the dashboard keeps the previous cell and reason and
  warns on stderr, with no age limit, so the page can show an old good result
  for a project whose runs have become unreadable.
- `glitter-gl` has a shim a single pin cannot fully exercise.
  `glitter-gl.ffi-compat` resolves `ffi/write`'s argument order at load and has
  two branches; a run pinned to one jolt only ever takes one of them. A
  two-entry matrix over an old and a new jolt would cover both.
- `fleet.json` is a hardcoded list, so a new repository is invisible to the
  fan-out until someone edits it. The dashboard still lists it under "Not in the
  fleet yet". Discovery by topic or by the App's installation would be quieter
  but would also silently change what the canary covers.

## Licence

Copyright (c) 2026 Burin Choomnuan.

Distributed under the Eclipse Public License 2.0. The full text is in
`LICENSE`. SPDX identifier: `EPL-2.0`.
