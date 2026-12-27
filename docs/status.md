# Current status

The Mac mini and MacBook run Tailmon 0.4.6, including the bundled local agent.
Both installations retain their previous 0.4.5 bundle under
`~/Library/Application Support/Tailmon/Rollbacks/`. This is a local fleet build.

Menu cards, the live count and the menu-bar letters share timestamped presence
observations. The Windows agent is compatible with this change. Details of
the observation deadlines and degraded states are in [architecture.md](architecture.md).
Verification and earlier deployments are in [progress.md](progress.md).

The Windows agent runs a 0.4.7 build, which reads GPUs of any vendor. The previous
exe is beside it as `tailmon-0.3.0.exe`.
