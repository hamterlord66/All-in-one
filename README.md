# StaffCoreAll

Paper staff utilities and moderation for Paper 1.21.1+ and Java 21. LuckPerms is
the permission source; it is soft-depend and required by default. Without it,
set `allow-no-luckperms: true` to retain member utilities only.

## Build and install

Push or merge changes to `main` (or manually run **Build StaffCoreAll** under
Actions). The workflow compiles the plugin and uploads
`StaffCoreAll-1.0.0.jar` as the `staffcoreall-plugin` artifact. Download that
artifact, place the JAR in the server's `plugins` folder, and restart Paper.
Build locally with `mvn package`; the JAR is in `target/`.

Install LuckPerms on the server. Tier groups are exactly `admin`, `manager`,
`owner`, and `coowner`; group-name case matching can be relaxed with
`case-insensitive-groups`. Grant `staffcore.bypass` and
`staffcore.bypass.blocked` only to trusted owners/console. Member commands are
available to everyone. Admin, manager, and owner access is determined from
LuckPerms group membership, not Bukkit operator status.

Confirmation codes and authorization requests are intentionally memory-only;
they expire and are not restored after restart. Persistent spawn, bans, mutes,
strikes, warnings, and demotion records use YAML. Audit entries append to
`plugins/StaffCoreAll/audit.log`.

The configured `data-storage` currently supports YAML only; SQLite is not yet
implemented. Set strike demotion count and timeouts in `config.yml`. Group
demotion uses LuckPerms' API and removes the player's inherited staff groups,
then adds `default` when that group exists.
