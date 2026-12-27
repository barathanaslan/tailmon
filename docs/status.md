# Current status

The Mac mini runs 0.4.8, the MacBook 0.4.6, both with the bundled agent. Previous bundles
are under `~/Library/Application Support/Tailmon/Rollbacks/`.

Menu cards, the live count and the menu-bar letters share timestamped presence
observations. The Windows agent is compatible with this change. Details of
the observation deadlines and degraded states are in [architecture.md](architecture.md).
Verification and earlier deployments are in [progress.md](progress.md).

The Windows agent runs the 0.4.7 release, which reads GPUs of any vendor. The previous
exe is beside it as `tailmon-0.3.0.exe`.
