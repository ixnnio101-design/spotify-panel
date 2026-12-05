# Integrations

External services belong under this package tree so the core mod entry point stays separate from provider-specific code.

## Spotify

`me.spotifypanel.integrations.spotify` contains the Spotify API client, authentication, token storage, library and playback logic, cache, commands, and the Minecraft world-space panel integration.

Future integrations should be added as sibling packages under `me.spotifypanel.integrations` (for example, `...integrations.youtube`) rather than being mixed into the Spotify implementation.
