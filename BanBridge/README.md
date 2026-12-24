# BanBridge

A standalone Paper plugin for the Practice backend. It listens to LiteBans API ban and unban events, forwards authenticated punishment data through Velocity to SMPCore, and transfers online banned players to the SMP backend.

## Requirements

- Java 21+
- Paper 1.21.11+
- LiteBans installed on the Practice backend.
- Velocity with the BungeeCord plugin-message channel enabled.
- SMPCore installed on SMP with the matching JailBridge listener.

## Build

LiteBans is a paid plugin and is not redistributed here. Copy your licensed jar to `BanBridge/libs/LiteBans.jar`, then:

```bash
cd BanBridge
mvn clean package
```

Output: `BanBridge/target/BanBridge-1.0.0.jar`.

Install the jar on Practice. Set `target-server` to the exact SMP backend name in `velocity.toml`.

## Shared secret

1. Set a long random value in `plugins/BanBridge/config.yml` as `bridge-secret`.
2. On SMP, run `/setjail` once to create `plugins/SMPCore/jail.yml`.
3. Set the exact same value at `bridge.secret` in `plugins/SMPCore/jail.yml`.
4. Restart both backends.

Do not publish or reuse the secret elsewhere.

## Flow

- LiteBans `entryAdded` for a ban -> BanBridge sends an authenticated `BAN` payload to SMP over Velocity's `Forward` subchannel, then requests a player transfer to SMP.
- SMPCore writes the ban into its own punishment ledger and jails the player on arrival.
- LiteBans `entryRemoved` for a ban -> BanBridge sends an authenticated `UNBAN` payload so SMPCore can release the matching imported sentence.
- Temporary ban expiry is enforced by the imported expiry timestamp in SMPCore, even if no explicit unban event is emitted.

The player transfer is delayed briefly after forwarding so the punishment record can be persisted before the player joins SMP.

## Operational notes

- Keep LiteBans on Practice as the source for Practice-origin bans. SMPCore does not need LiteBans installed on SMP; it stores and enforces the imported sentence internally.
- If you want LiteBans to remain installed on SMP for unrelated reasons, configure its server scopes carefully so Practice bans do not reject players before they reach the jail.
- Online ban routing requires the player to be connected to Practice when the ban event fires. If a player is already offline when banned, BanBridge cannot transfer an offline player; a future Velocity pre-connect integration would be needed to redirect later connection attempts.
- Unban forwarding needs at least one player online on Practice to carry the BungeeCord plugin message. If the Practice backend is empty at the moment of unban, the imported sentence remains until its expiry or staff release.
- Test the installed LiteBans build's event ordering and Velocity forwarding on a staging server before production use.
