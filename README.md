# PZVulkanFramework

[Русская версия](README_RU.md) · 0.23.11 · **Experimental**

PZVulkanFramework is an unofficial client rendering mod for Project Zomboid. It can render supported UI, tiles, models and effects with Vulkan. The optional Full Vulkan frame mode builds a world image on a private Vulkan target and presents it with a separate HUD pass. OpenGL is still required for the game, some resource preparation and fallback.

The current target is **Windows x64, Project Zomboid 42.23.0, revision `bda9fe80f6` (Steam BuildID 27379912), ZombieBuddy 2.3.4**. Other builds are unverified. On an AMD Radeon RX 7900 XTX, a single-player session reached the menu and displayed the world using Full Vulkan frame at 1920×1080. Resizing the window to 2560×1440 switched presentation to OpenGL. Returning to 1920×1080 restored Vulkan without a restart. Visual coverage is incomplete and no FPS gain has been established.

## Installation

1. Install the matching game and [ZombieBuddy 2.3.4](https://github.com/zed-0xff/ZombieBuddy/releases/tag/v2.3.4) using its installation instructions. The Java agent must be active. Run the game once to initialize a new profile before enabling mods.
2. Close the game. Extract the binary ZIP into the profile's `Zomboid/mods` folder. Check for `mods/PZVulkanFramework/42/mod.info` and `mods/PZVulkanFramework/common/media/lua/client/PZVK`. Avoid a second nested mod folder.
3. Enable ZombieBuddy and PZ Vulkan Framework in Mods. Review the Java mod approval prompt for the JAR you installed. Restart the game completely.
4. Start with a separate single-player profile and a window up to 1920×1080. Open **Options → Mods → Vulkan shaders**. Apply changes and restart for settings marked as requiring a restart.

The runtime uses the game's Java 25 and LWJGL 3.4.1 family, a Vulkan-capable GPU and a current Windows driver supporting OpenGL and Vulkan. Shared paths also require compatible external memory and semaphore support on the same adapter. Linux, macOS, other GPUs and multiplayer have no validation claim here.

To uninstall, disable the mod, quit the game and remove only `Zomboid/mods/PZVulkanFramework`. The optional generated cache under `Zomboid/cache/PZVulkanFramework` can be removed with the game closed. Leave shared mod options and ZombieBuddy in place if other mods use them.

## Modes and controls

| Setting | Behavior |
| --- | --- |
| Full Vulkan frame | Off by default. Takes precedence over individual world, chunk and actor options. Waits for world readiness, then presents supported packets directly. |
| Vulkan world renderer | Alternative mode that retains compatible world results for composition with native passes. Requires actor appearance. |
| Vulkan chunk producer / Direct Vulkan chunk scene | Individual chunk options outside the world profiles. Direct scene sampling requires the producer. |
| Chunk and model caches | Auto or a fixed memory budget. Larger budgets can increase video memory usage. |
| Pixelated 3D models / Vulkan actor appearance | Enabled by default. Control texture sampling and supported skin and clothing preparation. |
| FSR 1 quality | Off by default. Single viewport scaling on supported paths. Select native output first when diagnosing artifacts. |
| Shader effects | One visual overhaul and regular effects, up to eight in total. Individual effects start disabled. Check diagnostics for the live capabilities of the selected path. |

Uncapped frame rate is available under Display. Driver limits and VSync still apply. Lua mods can call `PZVK.getCapabilities()`, `PZVK.getDiagnostics()` and `PZVK.registerEffect()` after loading `PZVK/API`. See [the bundled examples](lua/Examples.lua). Java hooks require ZombieBuddy even when an effect is written entirely in Lua.

## Build and tests

Use Windows x64, Python 3.12 or newer and a JDK 25 with `java` and `javac` on PATH or in JAVA_HOME. The build reads the locally installed `projectzomboid.jar` and `ZombieBuddy.jar` from the game directory. The first build downloads hash-pinned LWJGL and AMD inputs from Maven Central and GitHub. No game content is downloaded.

From the repository root run

```powershell
python tools/build.py
```

The build discovers Steam libraries via the current Windows Steam registration. Set `PZ_GAME_ROOT` to the game directory or pass `--game "PATH_TO_GAME"` for a manual override. Both local JARs must match the pinned build. A mismatch stops the build so the affected hooks can be reviewed.

The output includes `build/PZVulkanFramework/`, `build/PZVulkanFramework-0.23.11.zip` and `build/PZVulkanFramework-0.23.11-source.zip`. Keep the matching source ZIP alongside every binary release.

| Command | Purpose |
| --- | --- |
| `python tools/build.py --test` | Build and check the packaged patch inventory, target signatures, frame policy, queue and PNG parser. |
| `python tools/build.py --gpu-test` | Also render synthetic data offscreen. Requires the Vulkan SDK validation layer visible to the Vulkan loader. |
| `python tools/build.py --clean` | Remove build output and the local dependency cache. |

## Architecture and limitations

* [Java sources](src/pzvk/vulkan) contain the version gate, ZombieBuddy patches, frame packets, GPU resources, presentation and Lua bindings. The entry package is separate from the hook packages so an unsupported revision can decline activation.
* [Shaders](shaders) compile to SPIR-V with shaderc. Stock body atlas programs are read from the local game and checked before use. Changes to a stock shader can disable its adapter.
* [Lua](lua) provides settings, effects and a scripting API. [Tools](tools) build the mod and [tests](tests) exercise individual contracts. The mod metadata is in [mod.info](mod.info).

Full-frame output is limited to 1920 pixels wide and 1080 pixels high. Exceeding either limit switches presentation to the native renderer. A resource failure can suspend the mode until restart. Buildings and wheels were visible in the tested scene, but some vehicles appeared as wheels without bodies. The character preview was also missing. In-world character rendering still needs visual confirmation. Some objects, lighting and effects may be missing or incorrect.

Avoid combining the mod with other window, framebuffer or rendering replacements. For a black screen or incorrect models, disable Full Vulkan frame and the world renderer, restart, then compare with the mod disabled. For a missing Java backend check the mod directory, game revision, agent, JAR approval and `[PZVulkanFramework]` messages in `console.txt`. Look for an increasing Vulkan frame count under FULL FRAME. The HUD can show `Vulkan canvas` while a frame is being prepared. During resolution fallback the status reads `native present` and the Vulkan counter stops. Packet counts alone cannot confirm that a particular model is visible.

## License

The project's own code is licensed under the [GNU General Public License version 3 only](LICENSE) (`GPL-3.0-only`). There is no special linking exception. [Third-party notices](THIRD_PARTY_NOTICES.md) identify external components and source locations. The game and ZombieBuddy are obtained separately and retain their own terms.
