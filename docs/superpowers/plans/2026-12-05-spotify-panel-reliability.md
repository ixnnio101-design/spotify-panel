# Spotify Panel Reliability Implementation Plan

**Base:** `a387f679b20cbd596c15810eb00d22db4f3aeb75` (not current `main`).

**Goal:** Fix the requested cache, pagination, Spotify 429, scroll callback, and refresh-token storage defects while reducing the responsibility of `SpotifyClient`.

**Architecture:** Add focused shared helpers for cache pinning, pagination validation, Spotify API error parsing, and AES-GCM token persistence. Extract HTTP transport/cache/cooldown and paginated library reads from `SpotifyClient` into dedicated client classes. Keep the existing playback and UI behavior intact.

**Tasks:**
1. Add regression tests for cache pinning, offsets beyond 1,000, quota error parsing, and token encryption.
2. Implement those helpers; update cache eviction and all offset/cursor pagination loops to follow Spotify's continuation metadata with progress/overflow checks.
3. Extract Spotify HTTP transport and library pagination into `SpotifyApi` and `SpotifyLibraryApi`; distinguish ordinary rate limiting from `QUOTA_EXCEEDED`, honor `Retry-After`, and avoid retry storms.
4. Fix GLFW scroll callback registration so it is associated with the current native window handle and chains the previous callback when the panel does not consume input.
5. Encrypt persisted refresh tokens with AES-GCM, atomically migrate existing plaintext config on load, and never fall back to writing plaintext when encryption fails.
6. Run unit tests and the Gradle build; inspect the branch diff and GitHub Actions results.

**Constraints:** Do not change `main`; preserve Minecraft 1.21.11, Fabric API, and Java 21 compatibility; do not change playback UX beyond error handling; document that the sidecar key protects the JSON file at rest but is not equivalent to an OS credential vault.
