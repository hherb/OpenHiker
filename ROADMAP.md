# ROADMAP

Planned work that is not started yet. Where to start on an item is in `HANDOVER.md`. Remove an item here once
it has landed. The original phased plan (phases 1–6, all done on Apple platforms) is kept for history in
`docs/planning/roadmap.md`.

---

## Health of the codebase (do first)

| Item | What | Where |
|---|---|---|
| **Android test coverage** | Service and ViewModel tests | #23 |

## Feature parity

| Feature | iOS | watchOS | macOS | Android | Spec |
|---|---|---|---|---|---|
| Trail overlay rendering from the routing DB (`routing_edges`) | todo | **done** | todo | todo | `docs/TODO/<platform>/trail-overlay-rendering.md` |
| GPS fix plausibility check during guidance | done | done | n/a (no guidance) | todo | `docs/TODO/Android/gps-fix-plausibility.md` |
| Shared tile lookup (browsing and downloading share regions and one disk cache) | todo | n/a | todo | **done** | `docs/TODO/<platform>/shared-tile-lookup.md` |

## Release blockers

- **Community route upload:** provision a GitHub bot token and embed it, obfuscated, on Apple and Android
  (`GitHubRouteService`, both platforms). Until then, uploads cannot work.
