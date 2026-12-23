# BinerConnector

BinerConnector links a BinerCraft website account to a real Minecraft account and synchronizes network-wide playtime and rank.

## Modules

- **BinerConnector-Velocity.jar** discovers backend servers registered in Velocity, publishes their names to the website and processes commands targeted at the proxy.
- **BinerConnector-Paper.jar** provides /connect-site with a six-digit code, verifies the player's in-game UUID, tracks local playtime, reads the LuckPerms primary group when available, and processes paid shop deliveries.

The API aggregates each player's playtime from every configured Paper server. A LuckPerms primary group named default is displayed as member.

## Build

Requires JDK 21 and Maven 3.9+:

    mvn -B clean package

Artifacts:

- paper/target/BinerConnector-Paper.jar
- velocity/target/BinerConnector-Velocity.jar

## 1. Configure the BinerCraft PHP API

Generate a long random secret (at least 32 bytes). Put it in the server-only BCN/binercraft/bapi/config.local.php file:

    'connector_secret' => 'YOUR_LONG_RANDOM_SECRET',

Alternatively set the environment variable BINERCONNECTOR_SECRET.

Never put this secret in frontend JavaScript, GitHub source, or a public file. Use the same secret in the Velocity and every Paper plugin configuration.

## 2. Install on Velocity

Copy BinerConnector-Velocity.jar into the proxy plugins directory and restart Velocity once.

Edit plugins/binerconnector/config.properties:

    api-base-url=https://binercraft.ir/bapi/api/connector
    api-key=YOUR_LONG_RANDOM_SECRET
    server-sync-interval-seconds=30
    command-poll-interval-seconds=5
    allowed-command-prefixes=send,server,alert

The Velocity module reads the names of registered backends from Velocity and makes them available in the website shop editor.

## 3. Install on every Paper server

Copy BinerConnector-Paper.jar into every backend server's plugins directory. Start each server once, then edit plugins/BinerConnector/config.yml.

Example for a backend registered as survival in velocity.toml:

    api-base-url: "https://binercraft.ir/bapi/api/connector"
    api-key: "YOUR_LONG_RANDOM_SECRET"
    server-id: "survival"
    stats-sync-seconds: 60
    command-poll-seconds: 5
    allowed-command-prefixes:
      - "lp user"
      - "lp group"
      - "eco give"
      - "give"

Each Paper server must use its exact unique Velocity backend name as server-id. Install LuckPerms on the Paper servers if you want BinerConnector to read real primary groups. Without LuckPerms, the plugin reports member.

## 4. Link a player account

1. The player signs in to binercraft.ir and opens /profile.
2. The player generates a one-time six-digit code.
3. In-game, the same player executes:

       /connect-site 123456

4. The code is valid for five minutes and can only be used once. The website verifies the UUID supplied by the Paper server; players cannot choose another UUID in the browser.

## 5. Configure shop products

In the BinerCraft admin panel, edit a product and choose one of:

- **No Minecraft command** — normal website product.
- **All Paper servers** — dispatches once to each registered Paper backend.
- **A named Paper server** — dispatches only to that backend.
- **Velocity** — dispatches through the proxy console.

Enter one console command without a leading slash. Supported placeholders:

- {player} — linked Minecraft username
- {uuid} — linked Minecraft UUID
- {server} — receiving server id (velocity for proxy commands)
- {product} — BinerCraft product id

Example:

    lp user {player} parent set vip

The command is queued only after the checkout is paid (wallet payment) or the payment provider confirms success. Products with a configured Minecraft command require a linked Minecraft account before checkout.

## Command safety

Commands are sent only from the authenticated BinerCraft API to the configured destination. Each Paper/Velocity plugin also checks its local allowed-command-prefixes list. Keep that list narrow and allow only commands you intend to run from the shop. Do not expose the connector API key to players or browser code.

## Compatibility

This release targets Java 21, the Paper 1.21.11 API and the Velocity 3.4 API line. Check the target server's Java requirement before deployment. API network requests are performed off the Paper main thread.