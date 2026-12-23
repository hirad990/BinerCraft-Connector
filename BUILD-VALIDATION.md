# Build compatibility

This repository is built with JDK 21 and Maven 3.9+.

- Paper adapter targets the Paper 1.21.11 API line.
- Velocity adapter targets the Velocity 3.4 API line.
- LuckPerms API is a provided dependency; install LuckPerms on Paper backends to publish real primary groups.

The CI workflow packages both platform JARs from the shared common module.