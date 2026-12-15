<div align="center">

# Leaf-Fork (`1.21.11`)

**Inoffizieller Performance-Fork von [Winds-Studio/Leaf](https://github.com/Winds-Studio/Leaf) mit Balanced Multi-Thread Async Redstone, Async Dropped Items & Live-Telemetrie-Bars**

[![License: GPL-3.0](https://img.shields.io/badge/Binary_License-GPL--3.0--only-blue.svg)](licenses/GPL-3.0.txt)
[![Patches: MIT](https://img.shields.io/badge/Fork_Patches-MIT-green.svg)](licenses/MIT.txt)
[![Minecraft Version](https://img.shields.io/badge/Minecraft-1.21.11-brightgreen.svg)](https://github.com/NichtGeox/Leaf-Fork/releases)

</div>

> **⚠️ Hinweis (Inoffizieller Fork):** Dies ist ein unabhängiger Fork von [Winds-Studio/Leaf](https://github.com/Winds-Studio/Leaf) (Branch `ver/1.21.11`). Bitte melde Probleme zu den Async-Redstone-/Async-Item-Features ausschließlich hier im [Leaf-Fork Issue Tracker](https://github.com/NichtGeox/Leaf-Fork/issues), nicht beim Upstream-Leaf-Team.

---

## ✨ Neue Features im Fork

- **Balanced Multi-Thread Async Redstone (`ForkJoinPool` / `SlotRotatingPool` + Union-Find):**
  Zerlegt unabhängige Redstone-Schaltkreise automatisch per Union-Find in isolierte Inseln und berechnet deren Signal-/Routing-Phase lastbalanciert auf bis zu `async.redstone.threads` Worker-Threads – ohne Cross-Circuit-Races. `ComparatorBlock` liest per Read-Only-Fast-Path sicher und schaltet deterministisch auf dem World-TickThread.
- **Async Dropped Items (`ItemEntity`):**
  Berechnet Item-Bewegung, Gravitation, Boden-/Wandkollisionen, Bubble-Column-/Soul-Sand-Auftrieb und $O(N)$-Spatial-Grid-Merging parallel auf dem Worker-Pool, mit Zero-Copy-Snapshot-Commit auf dem Main-Thread.
- **Slot-Rotating CPU-Balancing (`balance <pool> <budget>`):**
  Erlaubt getrennte Pool- und Budget-Größen (z. B. `4` Worker-Threads mit `2` aktiven Budget-Slots = `~50%` Auslastung je Worker via Fair Least-Busy/Round-Robin-Rotation, ohne künstliche Pausen).
- **Live-Telemetrie-Bars (`/cpubar`, `/chunkbar`, `/redstonebar`, `/itembar`):**
  Bossbars im Purpur-`/tpsbar`-Stil:
  - `/cpubar`: Zeigt Gesamt-Server-CPU (`100%` je aktivem Thread, z. B. **Max `1200%`** bei 12 Threads) aufgeschlüsselt nach **Main-Thread**, **Worker**, **MSPT** & **Threads**.
  - `/chunkbar`: Zeigt den heißesten Lag-Chunk (`world: BlockX, BlockZ (C:cX,cZ)`), Tick-`Impact %`, `ms`, `% Gesamt-Anteil` und **Hauptursache** (`Entities`, `Hopper/BE`, `Blocks/RS`).
  - `/redstonebar` & `/itembar`: Worker-Auslastung, `Pool-Share`, **Redstone-/Item-Hotspot (`Wo:`)**, MSPT & Threads (`4T` / `4T@50%`).
- **Async `ExperienceOrb` (`/leaf xp`) & SMP-Optimierungen:**
  Parallele XP-Orb-Physik + $O(N)$-Spatial-Grid-Merging über `SlotRotatingPool`, **Trichterloren-Cooldown (`optimize-hopper-minecarts`)** für volle/leere Minecarts und **Mass-Farm-Collision-Bremse (`optimize-mass-collisions`)**.
- **Live-Konfiguration In-Game (`/leaf redstone`, `/leaf items`, `/leaf xp`, `/leaf chunks`):**
  Aktivieren/Deaktivieren, Thread-Skalierung, Budget-Balancing, `Pool-Share` und Top-5-Lag-Chunks im laufenden Betrieb ohne Server-Neustart.
- **Automatisierte Tests:**
  `AsyncRedstoneTestSuite` (18 Tests, inkl. `SlotRotatingPoolTest`), `AsyncItemTestSuite` (6 Tests), `SmpOptimizationsTestSuite` (4 Tests) und `CpuBarTestSuite` (2 Tests) = **30/30 Unit-Tests bestanden**.

---

## ⌨️ Commands

| Command | Beschreibung |
| :--- | :--- |
| `/cpubar` | Selbsterklärende Live-Bossbar für Gesamt-CPU (bis `1200%` bei 12T), Main-Thread, Worker & MSPT |
| `/chunkbar` | Live-Bossbar für den schwersten Lag-Chunk inkl. Block-/Chunk-Koordinaten, Impact `%` & Ursache |
| `/redstonebar` | Live-Bossbar für Async-Redstone-Last, Hot-Spot (`Wo:`), MSPT & Thread-Auslastung |
| `/itembar` | Live-Bossbar für Async-Items, Item-Anzahl, CPU & Hotspot-Koordinaten |
| `/leaf chunks [world]` | Listet die Top-5-Lag-Chunks mit Koordinaten, `ms`, `% Tick`, `% Ges.` & Breakdown auf |
| `/leaf redstone async <true\|false>` | Async Redstone im laufenden Betrieb an-/ausschalten |
| `/leaf redstone threads <count>` | Worker-Thread-Anzahl für Async Redstone live ändern |
| `/leaf redstone budget <0\|1-pool>` | Aktive Concurrent-Budget-Slots auf dem Redstone-Pool begrenzen |
| `/leaf redstone balance <pool> <budget>` | Pool- & Budget-Größe gemeinsam setzen (z. B. `balance 4 2` → `4T@50%`) |
| `/leaf items async\|threads\|budget\|balance` | Async Dropped Items im laufenden Betrieb steuern & balancieren |
| `/leaf xp async\|threads\|budget\|balance` | Async ExperienceOrbs im laufenden Betrieb steuern & balancieren |

---

## 🛠️ Aus dem Quellcode bauen & testen

Voraussetzung: **JDK 21+** (Windows / Linux / macOS).

```bash
# 1. Patches anwenden
./gradlew applyAllPatches

# 2. Mojmap Paperclip server.jar bauen
./gradlew createMojmapPaperclipJar

# 3. Fork-Tests ausführen (30 Unit-Tests)
./gradlew :leaf-server:test \
  --tests "org.dreeam.leaf.async.*" \
  --tests org.purpurmc.purpur.task.CpuBarTestSuite
```

Das fertige Binary liegt anschließend unter `leaf-server/build/libs/leaf-paperclip-1.21.11-R0.1-SNAPSHOT-mojmap.jar`.

---

## ⚖️ Lizenz, Paperclip & Minecraft EULA

- **NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.**
- **Keine Mojang-Binaries enthalten:** Sowohl dieses Repository als auch die unter [Releases](https://github.com/NichtGeox/Leaf-Fork/releases) bereitgestellte `server.jar` nutzen den Open-Source-Bootstrapper **QuantumLeaper / Paperclip** (`cn.dreeam.leaper.*`). Die JAR enthält **keine** proprietären `net.minecraft`-Klassen; beim ersten Start lädt der Nutzer den offiziellen Mojang-Server direkt herunter (erfordert Akzeptanz der [Minecraft EULA](https://www.minecraft.net/en-us/eula) in `eula.txt`).
- **Lizenzen:**
  - Kompilierte/verteilte Binaries (`server.jar`): **`GPL-3.0-only`** ([`licenses/GPL-3.0.txt`](licenses/GPL-3.0.txt)). Der vollständige Corresponding Source gemäß GPL-3.0 §6 ist in diesem Repository öffentlich verfügbar.
  - Fork-Patches & Build-Skripte: **`MIT`** ([`licenses/MIT.txt`](licenses/MIT.txt)), sofern nicht abweichend im Patch-Header angegeben.
  - Details & Drittanbieter-Hinweise: [`LICENSE.md`](LICENSE.md) und [`NOTICE.md`](NOTICE.md).

---

## 🙏 Credits & Upstream-Projekte

Dieses Projekt basiert auf der Arbeit großartiger Open-Source-Projekte:
- **[Winds-Studio/Leaf](https://github.com/Winds-Studio/Leaf)** (Upstream Leaf 1.21.11 Fork, Paperweight & QuantumLeaper)
- **[PaperMC/Paper](https://github.com/PaperMC/Paper)** & **[PaperMC/paperweight](https://github.com/PaperMC/paperweight)**
- **[PurpurMC/Purpur](https://github.com/PurpurMC/Purpur)** (`/tpsbar` / `BossBarTask`-Grundlage)
- **[Alternate Current](https://github.com/SpaceWalkerRS/alternate-current)**, **[Gale](https://github.com/Dreeam-qwq/Gale)**, **[Pufferfish](https://github.com/pufferfish-gg/Pufferfish)**, **[SparklyPaper](https://github.com/SparklyPower/SparklyPaper)**, **[Canvas](https://github.com/CraftCanvasMC/Canvas)**, **[Moonrise](https://github.com/Tuinity/Moonrise)** & **[Lithium](https://github.com/CaffeineMC/lithium)** (via Upstream Leaf)
