# Changelog

## 0.23.11 · Experimental

- Confirm 1080p Full Vulkan world presentation, automatic 1440p native fallback and recovery at 1080p on Windows x64 with a Radeon RX 7900 XTX. Vehicle bodies and the character preview can still be missing.
- Hide the separate world presenter's idle OpenGL status while Full Frame owns presentation.
- Document the native shader compiler revision and how to rebuild it from source.
- Target Project Zomboid 42.23.0 revision `bda9fe80f6` and ZombieBuddy 2.3.4. Check the game revision before registering rendering hooks.
- Update actor depth selection and the fog depth test for the installed renderer.
- Allocate Vulkan extension lists outside the LWJGL thread stack.
- Read stock body atlas shader sources from the game and verify them locally.
- Build the renderer and shaders from source, pin dependency hashes and produce matching binary and source archives.
- Use the `pzvk.vulkan` Java namespace. Lua API version 3 and the mod ID remain unchanged.

## 0.23.10

- Limit Full Vulkan frame to 1920×1080, return to native output above either limit and resume at a supported resolution.
- Accept nonpacked 8-bit grayscale PNGs for vehicle wheel texture restoration.

## 0.23.9

- Keep startup and loading on the native path until the world is ready.

## 0.23.8

- Combine supported animated doors and tiles in a Vulkan chunk pass.

## 0.23.0

- Introduce the opt-in full-frame Vulkan alpha with a HUD pass.
