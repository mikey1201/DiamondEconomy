# DiamondEconomy

A lightweight, configurable economy plugin that bridges Vault with physical Minecraft items. One configured item equals one currency unit—players deposit and withdraw whole items, while balances, payments, and Vault transactions support two decimal places (`0.01`).

Works on Paper, Purpur, Leaf, Folia, and Spigot (compiled for Java 17).

[Features](#features) · [Installation](#installation) · [Commands & Permissions](#commands--permissions) · [Configuration](#configuration) · [Upgrading & Migration](#upgrading--migration) · [PlaceholderAPI](#placeholderapi) · [Good to Know](#good-to-know) · [Building from Source](#building-from-source)

## Features

* **Configurable Currency:** Tired of Diamonds? Switch to Emeralds, Gold Ingots, Amethyst Shards, or any item via `config.yml`, and customize the currency symbol (e.g., `⬧`, `$`, `€`).
* **Custom Item Protection:** `/deposit` only pulls from your main inventory and hotbar (never offhand) and skips custom server items with lore, enchantments, CustomModelData, PersistentData tags, damaged gear, or filled containers (like shulker boxes and bundles). Plain anvil-renamed diamonds are still accepted by default, and every check is configurable.
* **Smart Withdrawals:** `/withdraw` fills matching plain stacks first before taking empty slots and never drops items on the ground. `/withdraw <amount>` requires enough space for the full amount, while `/withdraw all` withdraws as many whole items as fit and leaves the rest in your balance.
* **Vault & Towny Integration:** Hooks into [Vault](https://github.com/MilkBowl/Vault) at `Highest` priority for shops, auction houses, and Towny towns/nations (named accounts up to 64 characters). Vault is optional if you just want standalone commands. *(Note: Vault's separate shared bank API is not supported.)*
* **SQLite & Optional MySQL/MariaDB:** Uses a local SQLite database (`economy.db`) with zero setup by default. Running a Velocity or BungeeCord network? Switch to MySQL or MariaDB and use the built-in `/de migrate mysql` tool to bring your existing data over.
* **Offline Payments & Controls:** Pay online or offline players with `/pay` (using exact account names; offline recipients get a chat notice on their next login), toggle incoming payments with `/paytoggle [on|off]`, and set optional min/max limits and cooldowns.
* **Paginated `/baltop` & Privacy:** Browse top balances across pages, see total visible supply, hide yourself with `/baltop toggle`, and optionally filter out zero balances or non-player (Towny) accounts.
* **Admin Tools & Audit Log:** Manage balances with `/eco give|take|set` and look up recent transactions by player or transaction ID with `/eco log [player] [page]`. Old log entries prune automatically in the background.
* **Built-In PlaceholderAPI Support:** Automatically registers `%diamondeconomy_*%` placeholders for scoreboards, tab lists, and holograms when [PlaceholderAPI](https://www.spigotmc.org/resources/placeholderapi.6245/) is installed.
* **Customizable Messages:** Full message customization and translation in `messages.yml` with legacy `&` color codes, hex colors (`&#55FFFF`), and MiniMessage (on Paper/Purpur/Leaf/Folia; Spigot uses legacy/hex).

## Dependencies

* **[Vault](https://github.com/MilkBowl/Vault)** — Optional, but recommended if you want shops, auction houses, or Towny to use DiamondEconomy.
* **[PlaceholderAPI](https://www.spigotmc.org/resources/placeholderapi.6245/)** — Optional, enables built-in `%diamondeconomy_*%` placeholders.

## Installation

1. Stop your server and drop `DiamondEconomy-2.0.0-rc.1.jar` into the `plugins/` folder. *(On a Velocity or BungeeCord network, install it on each backend server. If you already have an existing SQLite economy, check the [Migration](#upgrading--migration) section before switching to MySQL.)*
2. Install **Vault** and/or **PlaceholderAPI** if you plan to use them.
3. Start the server and run `/de` as an operator to confirm the version and active storage backend (default is SQLite at `plugins/DiamondEconomy/economy.db`).
4. Pick your `currency-item` in `config.yml` before opening the server to players, then test `/deposit 1`, `/balance`, and `/withdraw 1` (plus a shop purchase if you're using Vault).

If you have another economy plugin installed (like EssentialsX), check `/vault-info` to make sure Vault is using DiamondEconomy as the active provider.

## Commands & Permissions

Everyone can always check their own balance with `/balance`. All other defaults below apply unless changed in your permissions plugin.

| Command | Alias | Permission | Default |
| :--- | :--- | :--- | :--- |
| `/balance [player]` | `/bal` | `diamondeconomy.balance.others` *(for other accounts)* | Op |
| `/deposit <amount\|all>` | `/depo` | `diamondeconomy.use` | Everyone |
| `/withdraw <amount\|all>` | `/with` | `diamondeconomy.use` | Everyone |
| `/pay <player> <amount>` | — | `diamondeconomy.use` | Everyone |
| `/paytoggle [on\|off]` | — | `diamondeconomy.paytoggle` | Everyone |
| `/baltop [page]` | `/balancetop` | `diamondeconomy.use` | Everyone |
| `/baltop toggle` | `/balancetop toggle` | `diamondeconomy.use` and `diamondeconomy.toggle` | Everyone |
| `/eco give <player> <amount>` | — | `diamondeconomy.eco.give` | Op |
| `/eco take <player> <amount>` | — | `diamondeconomy.eco.take` | Op |
| `/eco set <player> <amount>` | — | `diamondeconomy.eco.set` | Op |
| `/eco log [player] [page]` | — | `diamondeconomy.eco.log` | Op |
| `/diamondeconomy [reload]` | `/de` | `diamondeconomy.reload` | Op |
| `/de migrate mysql [dryrun\|overwrite]` | — | `diamondeconomy.admin` *(server console only for live run)* | Op |

`diamondeconomy.admin` grants all permissions above and bypasses the `/pay` cooldown.

### Usage Examples

```text
/deposit 5              # Deposit 5 currency items
/depo all               # Deposit all eligible currency items in your inventory
/withdraw 64            # Withdraw 64 items (requires enough space for all 64)
/with all               # Withdraw as many whole items as fit in your inventory
/pay Steve 50           # Pay Steve 50.00 (works offline if they have an account)
/pay Alex 0.50          # Pay Alex 0.50
/paytoggle off          # Block incoming /pay requests (use 'on' or no args to toggle back)
/baltop 2               # View page 2 of the leaderboard
/baltop toggle          # Hide or show yourself on /baltop
/eco give Steve 1000    # Give Steve 1000.00 (must be > 0)
/eco take Alex 500      # Take 500.00 from Alex (must be > 0)
/eco set Herobrine 0    # Set Herobrine's balance to 0.00 (accepts 0)
/eco log Steve 2        # View page 2 of transactions involving Steve
/de reload              # Validate and reload config.yml and messages.yml
```

## Configuration

DiamondEconomy creates [config.yml](src/main/resources/config.yml) and [messages.yml](src/main/resources/messages.yml) in `plugins/DiamondEconomy/`.

Run `/de reload` after editing either file. Both files are validated together before anything is applied—if there's a syntax error or an invalid financial setting, your previous settings stay active and the console will tell you what went wrong. Invalid financial settings at startup will prevent the plugin from enabling so a typo can't accidentally switch your currency or database.

* **Changing storage settings requires a full server restart.**
* **Changing `currency-item` does not convert existing balances**—it changes which item players can deposit and withdraw. Make sure every server sharing a MySQL database uses the same currency item.

### Currency & Item Protection

| Key | Default | Description |
| :--- | :--- | :--- |
| `currency-item` | `DIAMOND` | Any valid Bukkit item material (e.g., `EMERALD`, `GOLD_INGOT`, `AMETHYST_SHARD`). |
| `currency-symbol` | `⬧` | Symbol shown in chat messages and Vault formatting. |
| `custom-item-protection.enabled` | `true` | Blocks damaged items, filled containers, and custom metadata during `/deposit`. Turn off to match by material only. |
| `custom-item-protection.ignore-lore` | `true` | Skip items that have lore. |
| `custom-item-protection.ignore-enchants` | `true` | Skip enchanted items and stored enchantments. |
| `custom-item-protection.ignore-custom-model-data` | `true` | Skip items with CustomModelData. |
| `custom-item-protection.ignore-persistent-data` | `true` | Skip items with PersistentDataContainer tags (ItemsAdder, Oraxen, crate keys, etc.). |
| `custom-item-protection.ignore-display-name` | `false` | Allows plain anvil-renamed items by default. Set to `true` to skip renamed items too. |

Withdrawals always give plain vanilla items. If you use custom items or crate keys that share your currency material, test them before opening deposits to players.

### Payments, Leaderboard, Caching & Logging

| Key | Default | Description |
| :--- | :--- | :--- |
| `pay.allow-offline` | `true` | Allow paying offline players who already have an account (queues a notice for their next login). |
| `pay.min-amount` | `0.01` | Minimum `/pay` amount. |
| `pay.max-amount` | `0` | Maximum `/pay` amount (`0` = unlimited; otherwise must be >= `min-amount`). |
| `pay.cooldown-seconds` | `0` | Per-player, per-server cooldown between `/pay` commands (`0`–`86400`; `0` = disabled). |
| `baltop.page-size` | `10` | Entries per page (`1`–`50`). |
| `baltop.cache-seconds` | `15` | How long leaderboard and rank queries stay cached (`0`–`3600`). |
| `baltop.show-total-circulation` | `true` | Show the total visible balance sum at the top of `/baltop`. |
| `baltop.exclude-non-player-accounts` | `false` | Hide non-player accounts like Towny towns/nations from `/baltop`. |
| `baltop.exclude-zero-balances` | `false` | Hide accounts with a `0.00` balance from `/baltop`. |
| `cache.balance-ttl-ms` | `2000` | How long balance reads stay cached in ms (`0`–`60000`). |
| `messages.use-prefix` | `false` | Prepend `prefix` from `messages.yml` to standalone messages. |
| `audit-log.enabled` | `true` | Record transactions for `/eco log`. |
| `audit-log.log-vault-transactions` | `true` | Also log third-party Vault deposits and withdrawals. |
| `audit-log.retention-days` | `30` | Days to keep audit entries (`0`–`36500`; `0` = never prune). |
| `audit-log.prune-interval-minutes` | `60` | How often background pruning runs (`1`–`10080`). |
| `check-for-updates` | `true` | Check Modrinth (with GitHub Releases fallback) on startup. |
| `bstats-enabled` | `true` | Enable anonymous bStats metrics. |

`messages.yml` supports legacy `&` codes, hex (`&#55FFFF`), and MiniMessage on Paper/Purpur/Leaf/Folia (use legacy/hex on Spigot). Keep placeholders like `{player}` and `{amount}` intact when translating.

### Storage

SQLite works out of the box with no extra configuration. For MySQL or MariaDB (`storage.type: mysql` or `mariadb`), create the database and a dedicated user with permissions to create/alter/index tables and read/write rows. Use the same database and `table-prefix` across every backend that shares balances, and prefer `verify-full` TLS for remote database connections.

| Key | Default | Description |
| :--- | :--- | :--- |
| `storage.mysql.host` | `localhost` | Database host or IP. |
| `storage.mysql.port` | `3306` | TCP port (`1`–`65535`). |
| `storage.mysql.database` | `diamondeconomy` | Database name. |
| `storage.mysql.username` | `root` | Database username (use a dedicated account in production). |
| `storage.mysql.password` | `""` | Database password (restrict read access on `config.yml` and backups). |
| `storage.mysql.table-prefix` | `de_` | Table prefix (up to 32 letters/digits/underscores). Different prefixes keep economies separate. |
| `storage.mysql.ssl-mode` | `disable` | `disable`, `trust` (encrypted, no cert check), `verify-ca` (verifies CA chain), or `verify-full` (verifies CA + hostname). |
| `storage.mysql.pool-size` | `10` | Max pooled connections per server (`2`–`50`). |
| `storage.mysql.connection-timeout-ms` | `5000` | Connection timeout in ms (`1000`–`60000`). |

## Upgrading & Migration

### Upgrading from v1.2.2

1. Stop the server and back up your entire `plugins/DiamondEconomy/` folder (and keep your old `1.2.2` JAR handy just in case).
2. Swap in `DiamondEconomy-2.0.0-rc.1.jar` and start the server on SQLite so it can upgrade your database in place.
3. On startup, DiamondEconomy automatically saves a backup of your old DB (`economy.db.v1.2.2.bak`), converts balances to exact cents, and imports `hidden_players.json` (archiving it to `hidden_players.json.migrated`).
4. Check the console for any warnings and verify a few player balances, hidden accounts, and your custom `messages.yml`. Note that custom-item protection, offline payments, visible supply, and audit logging are enabled by default in 2.0.

*Towny note:* v1.2.2 didn't track whether an account belonged to a player or a Towny town, so migrated legacy rows start as player accounts. If you enable `exclude-non-player-accounts`, older migrated Towny rows may still appear on `/baltop`, while newly created Vault non-player accounts will be filtered automatically.

### Migrating from SQLite to MySQL / MariaDB

Changing `storage.type` alone won't copy your balances over—use the built-in migrator:

1. Stop every server that will share the MySQL database, and back up both `plugins/DiamondEconomy/` and any existing destination database. Keep all other servers off until migration is verified.
2. On the server that has your `economy.db`, set `storage.type: mysql` and fill in your MySQL settings. Start only that server with no players allowed to join.
3. Run `/de migrate mysql dryrun` to preview what will be imported, totals, and any conflicts. This reads from a temporary copy and doesn't touch your SQLite files or MySQL.
4. From the **server console** (with zero players online), run `/de migrate mysql`. Local maintenance mode drains any active writes and pauses new ones while the import runs.
5. Check the console summary. Identical accounts are skipped; any account with a different balance, username, or flags in MySQL is flagged as a conflict and left alone. Only run `/de migrate mysql overwrite` after reviewing every conflict, since it replaces conflicting MySQL rows with SQLite data.
6. Verify a few balances, `/baltop`, and `/eco log`, then start your remaining backend servers and check `/de` on each one to confirm they're all using MySQL.

Pending offline notifications and audit logs are imported once into empty destination tables and skipped if already migrated or non-empty (check the console report). Your original `economy.db` and `hidden_players.json` are left untouched on disk.

## PlaceholderAPI

When PlaceholderAPI is installed, `%diamondeconomy_*%` placeholders register automatically (`<N>` is any rank from `1` to `100`).

Placeholders are served from memory and refreshed in the background so scoreboards and holograms don't lag the main thread. Because of that, the very first request for an uncached player or leaderboard can briefly show `0.00`, `-`, or an empty string until the background refresh finishes. Placeholder refreshes have a 1-second minimum interval even if you set command cache TTLs to `0`.

| Placeholder | Example Output | Description |
| :--- | :--- | :--- |
| `%diamondeconomy_balance%` | `1500.50` | Player's raw balance |
| `%diamondeconomy_balance_formatted%` | `1,500.50` | Balance with commas |
| `%diamondeconomy_balance_short%` | `1.5K` | Compact balance (`K`, `M`, `B`, `T`, `Q`) |
| `%diamondeconomy_rank%` | `1` | Player's 1-based `/baltop` rank (`-` if hidden/unranked) |
| `%diamondeconomy_currency_symbol%` | `⬧` | Configured currency symbol (alias: `%diamondeconomy_symbol%`) |
| `%diamondeconomy_baltop_name_<N>%` | `Steve` | Name of rank `N` (1–100) |
| `%diamondeconomy_baltop_balance_<N>%` | `1500.50` | Raw balance of rank `N` |
| `%diamondeconomy_baltop_balance_formatted_<N>%` | `1,500.50` | Comma-formatted balance of rank `N` |
| `%diamondeconomy_baltop_balance_short_<N>%` | `1.5K` | Compact balance of rank `N` |
| `%diamondeconomy_total_supply%` | `45,200.00` | Total visible economy supply |
| `%diamondeconomy_total_supply_short%` | `45.2K` | Compact total visible supply |

## Good to Know

* **Cross-server displays:** Balance and leaderboard caches are local to each backend server, so displays on Server B may lag behind a change on Server A until the cache expires (default 2s for balances, 15s for `/baltop`). Actual withdrawals and transfers always validate funds directly in the database.
* **Async vs. sync behavior:** Player and console commands (`/balance`, `/baltop`, `/pay`, `/paytoggle`, `/eco`) run database work on background threads, with financial mutations queued in submission order. Physical `/deposit` and `/withdraw`, Vault API calls, and RCON commands run synchronously—if those ever feel sluggish on MySQL, check your database latency.
* **Crashes & disputes:** Minecraft saves player inventories separately from database commits, so a hard server crash mid-transaction can leave items and balances out of sync. If you ever see a `RECONCILIATION NEEDED` warning in console (meaning a deposit commit dropped before confirmation), check `/eco log <player>` and server logs before reimbursing anyone.
* **Restoring backups:** Always stop all servers writing to the database before restoring a backup, and restore the matching plugin JAR and data together.

## Building from Source

Requires Maven and JDK 21+ to run the MockBukkit test suite (the plugin JAR itself targets Java 17 bytecode via `--release 17`):

```sh
mvn clean verify
```

Use `target/DiamondEconomy-2.0.0-rc.1.jar` when deploying (`original-*.jar` doesn't include shaded dependencies). The [CI workflow](.github/workflows/ci.yml) also verifies Java 17 bytecode, relocated service providers, `plugin.yml` version, and `LICENSE.txt`.

By default, MySQL tests skip locally when `DE_TEST_MYSQL_HOST` isn't set. To run the full suite against a disposable MySQL or MariaDB database (with permission to create/drop test tables), export `DE_TEST_MYSQL_PASS` and run:

```sh
DE_TEST_MYSQL_HOST=127.0.0.1 \
DE_TEST_MYSQL_PORT=3306 \
DE_TEST_MYSQL_DB=diamondeconomy_test \
DE_TEST_MYSQL_USER=de_test \
mvn clean verify
```

Licensed under the [MIT License](LICENSE.txt).
