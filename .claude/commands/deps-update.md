# Dependency Update Workflow

Research outdated dependencies and apply safe updates to `bb.edn` and `deps.edn`.

## Steps

### 1. Check outdated deps

Run:
```
bb deps:check
```

Capture the output table. If nothing is outdated, report that and stop.

Note: `bb deps:check` exits with code 1 when outdated deps are found — this is normal, not an error.

### 2. Categorize updates

Group the outdated deps by update type:
- **Major** (e.g. 1.x → 2.x) — breaking changes likely, requires research
- **Minor** (e.g. 1.2 → 1.3) — new features, check for deprecations
- **Patch** (e.g. 1.2.3 → 1.2.4) — bug fixes, generally safe
- **Git SHA** — check if the new commit is on a stable tag or main

### 3. Research each outdated dep

For each outdated dependency, gather release notes and breaking changes:

**For Maven/Clojars deps:**
- Use WebSearch for `<artifact-id> <old-version> <new-version> changelog` or `release notes`
- Check for migration guides on major bumps

**For GitHub-hosted deps (git coords):**
- Use `gh api repos/:owner/:repo/releases` to list releases between old and new
- Use `gh api repos/:owner/:repo/compare/:old-sha...:new-sha` for commit diff
- For major version bumps, also WebSearch for migration guides

**For bb.edn Babashka pods/deps:**
- Verify compatibility with the Babashka version in use (`bb --version`)
- Check pod compatibility matrix if available

**Research depth by category:**
- Patch: one-line summary is sufficient
- Minor: note new features and any deprecations
- Major: thorough research — list breaking changes, migration steps

### 4. Present summary

Show a table:

| Dep | Current | Latest | Type | Safe? | Notes |
|-----|---------|--------|------|-------|-------|
| ... | ... | ... | patch | ✅ | Bug fixes only |
| ... | ... | ... | major | ⚠️ | Breaking: see below |

Follow the table with:
- Details on any deps marked ⚠️ (breaking changes, migration needed)
- A recommendation: which deps to update now vs defer

Ask the user to confirm before applying any changes.

### 5. Apply approved updates

For each approved update:

**Maven/Clojars deps in `deps.edn`:**
- Edit the `:mvn/version` value directly

**Maven/Clojars deps in `bb.edn`:**
- Edit the `:mvn/version` value directly
- If the same dep appears in both files, update both to the same version

**Git deps (SHA-based):**
- Resolve the new tag to a SHA:
  ```
  git ls-remote https://github.com/:owner/:repo refs/tags/:new-tag
  ```
- Update `:git/sha`, `:git/tag` in the dep map

### 6. Verify

After applying updates:

1. Re-run `bb deps:check` — confirm updated deps no longer appear as outdated
2. Run `bb lint` — no new lint errors
3. Run `bb test` — all tests pass

If any step fails, investigate before proceeding. Do not mark the update as complete until verification passes.
