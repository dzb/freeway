# Freeway 2.0.8 Release Notes

> Version: 2.0.8 (2027-01-01) | Highlight: **flow fork/join merge visibility and `freeway-flow` audit convergence.**

2.0.8 fixes the `fork -> join -> downstream` context visibility gap in
`freeway-flow` and tightens the engine and graph model found during its audit.
The release is additive at the public API level; no types were moved or removed.

## Highlights

### Flow fork/join merge visibility

- A PARALLEL fork now stops each branch walk at a converging join gateway,
  waits for every branch scope to commit into the fork's parent frame, and only
  then runs the gateway task and its downstream. Downstream nodes see all
  merged branch writes, and updating a merged key after the join no longer
  conflicts with the branch that originally wrote it.
- Nested forks compose through a boundary chain: a join reachable from one
  inner branch keeps running in that branch's frame, while a join shared with
  an enclosing fork is deferred to the outermost fork.
- `join: "shared"` follows the same deferred gateway execution without branch
  write buffers.

### `freeway-flow` audit convergence

- Dead-path accounting keys skipped incoming flows by `Link` identity instead
  of rendered `from->to` text, so multiple conditional links between the same
  nodes are counted as distinct join inputs.
- Node lifecycle wrapping converges into `runNode()`, branch execution into
  `executeBranch()`, and LOOP-body re-arming into one cached `LoopBody`
  traversal.
- `FlowContextImpl` snapshot paths share one implementation; expression
  evaluation normalizes `and`/`or`/`not` and drops unreachable operator
  branches; unused constructors, imports, and redundant null checks are
  removed.
- `GraphSpec` entry validation and duplicate-link accounting are simplified,
  `Graph.start` is final, and parallel-join cache removal uses the same lock as
  its readers.

## Compatibility

- JDK 25+.
- No top-level public types were moved or removed.
- Behavior change worth reviewing: default `join: "merge"` join gateways and
  their downstream now observe all branch writes after merge (the previous
  last-arriving-branch frame behavior was a defect). Callers that relied on
  `join: "shared"` as a workaround can switch back to the default merge mode.

## Verification

- `jeno build`: all 7 modules compile against sibling classes.
- `freeway-flow`: 177 tests green; `freeway-boot` (including documentation
  consistency): 165 tests green.
- `ci/release-gate.sh 2.0.8` passes after version bump and lockfile refresh.
- Tagged release workflow builds the Jeno repository, publishes gh-pages,
  smoke-consumes it from Pages, and creates the GitHub release.
