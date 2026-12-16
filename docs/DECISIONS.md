# DECISIONS
Mirror of BUILD_STATE.json decisions with reasoning. Newest last.

1. Repo created through the REST API (POST /user/repos) because it did not exist; public as required.
2. docs/BUILD_PROMPT.md has the PAT redacted (public repo).
3. Backend package `msd` (derived from the Upscaler's proven `msu` infrastructure: tunnel chain, supervisor, keep-alive, event bus, black box); new domain modules for fetch, torrent, inspect, process, serve, package, gofile, manifest.
4. No host-frontend/ folder: this build host does not require a front-end.
5. Torrent mode requires an explicit risk acknowledgement because Colab's FAQ lists torrent downloading as disallowed (see FINDINGS).
