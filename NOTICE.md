# Third-Party Notices & Attributions

`NichtGeox/Leaf-Fork` builds upon several open-source projects and interacts with Minecraft server software at runtime. All trademarks belong to their respective owners.

## Mojang Studios / Microsoft (Minecraft)
- **NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.**
- Neither this repository nor published Paperclip/QuantumLeaper release binaries (`server.jar`) contain proprietary Minecraft server bytecode or game assets from Mojang Studios.
- At runtime, the QuantumLeaper/Paperclip bootstrapper (`cn.dreeam.leaper.*`) downloads the official Minecraft server JAR directly from Mojang's servers and applies open-source binary diffs locally. Use of the resulting runtime server requires accepting the [Minecraft EULA](https://www.minecraft.net/en-us/eula) (`eula=true` in `eula.txt`).

## Upstream Projects
- **[Winds-Studio/Leaf](https://github.com/Winds-Studio/Leaf)**
  Upstream Leaf 1.21.11 fork base, configuration framework, Paperweight setup, and QuantumLeaper patcher. Patches MIT/GPL-3.0; binaries `GPL-3.0-only`.
- **[PaperMC/Paper](https://github.com/PaperMC/Paper)** & **[PaperMC/paperweight](https://github.com/PaperMC/paperweight)**
  Core Minecraft server software patches and Paperweight build toolchain (MIT / GPL-3.0).
- **[PurpurMC/Purpur](https://github.com/PurpurMC/Purpur)**
  Upstream `BossBarTask` / `/tpsbar` implementation architecture (MIT), from which `/redstonebar` and `/itembar` in this fork are derived.
- **[SpaceWalkerRS / Alternate Current](https://github.com/SpaceWalkerRS/alternate-current)**
  Upstream fast Redstone engine (MIT) integrated via Paper/Leaf; `Leaf-Fork` builds parallel island scheduling on top of this pipeline.

## Leaf-Fork (`NichtGeox/Leaf-Fork`) Additions
- Original fork contributions (Balanced Multi-Thread Async Redstone via `ForkJoinPool` + Union-Find partitioning, Async Dropped Items physics + $O(N)$ spatial-grid merge, `/redstonebar`, `/itembar`, `/leaf redstone` & `/leaf items` runtime commands, and unit test suites) are provided under the **MIT License** (`licenses/MIT.txt`) for source/patches, and under **`GPL-3.0-only`** (`licenses/GPL-3.0.txt`) when distributed as part of compiled server binaries.
