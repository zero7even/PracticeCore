# BanBridge

A separate Paper plugin for the Practice backend. It listens to LiteBans API ban-entry events and asks Velocity to connect the affected online player to the configured SMP backend.

## Requirements

- Java 21+
- Paper 1.21.11+
- LiteBans installed on Practice and using the same shared punishment database as the network.
- Velocity with the BungeeCord plugin-message channel enabled.
- The SMP backend must implement the matching jail-on-arrival check against the shared punishment source. BanBridge only performs the Practice -> SMP transfer; it does not own jail state or punishment expiry.

## Build

LiteBans is a paid plugin and is not redistributed here. Copy the licensed jar from your Practice server into `BanBridge/libs/LiteBans.jar`, then:

```bash
cd BanBridge
mvn clean package
```

Output: `BanBridge/target/BanBridge-1.0.0.jar`.

Install the output jar on the Practice server. Configure `target-server: smp` to match the exact backend name in `velocity.toml`.

## Important behaviour

- Only `ban` entries are routed; mute, warn, and kick entries are ignored.
- The LiteBans API callbacks are asynchronous, so player access and plugin messaging are scheduled on the Bukkit server thread.
- The API event fires after LiteBans stores the entry. Test the event ordering against the installed LiteBans build to ensure the proxy transfer is issued before LiteBans completes its normal kick path.
- Unban handling and jail release are deliberately owned by SMPCore, which must re-check the active punishment state and restore the player's snapshot.
