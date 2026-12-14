# vneseah

An auction house for Paper and Folia with searchable listings, shulker previews and Vault payments.

Build with Java 25 and `gradle build`. Install `build/libs/vneseah-1.0.jar`, Vault and an economy provider. SQLite is the default; configure MySQL in `database.yml`. ViaVersion is optional for legacy client search.

| Command | Action |
| --- | --- |
| `/ah` | Browse, sort and search listings. Right-click a shulker box to inspect it. |
| `/ah sell <price>` | List the entire held stack for one total price. |
| `/ah mine` | Review or withdraw listings. |
| `/ah claim` or `/ah expired` | Collect pending deliveries and expired listings. |

Listings expire after 7 days. Sellers have another 14 days to reclaim unsold items. Grant `vneseah.sell` to allow listing and `vneseah.limit.<number>` to override the default five listings. `vneseah.limit.unlimited` removes the cap.

[MIT License](LICENSE)
