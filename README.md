# MotionSalt Downscaler

MotionSalt Downscaler is an Android video downscaling app. The current released app still uses Colab. The GitHub Actions-only processor is under migration and is **not** the default backend. Do not remove the Colab setup or install an unreleased build expecting a complete replacement.
The [migration branch](https://github.com/motionssalt/MotionSalt-Downscaler/tree/migration/actions-android-client) contains an Android debug preview. A synthetic GitHub Actions run verified private release upload and retrieval; production deployment remains blocked on its isolated runner and storage-only credential.

- [Actions processor setup and limits](docs/ACTIONS_SETUP.md)
- [Migration status](BUILD_STATE.json) and [verification log](docs/FINDINGS.md)
- [Current Android releases](https://github.com/motionssalt/MotionSalt-Downscaler/releases)
