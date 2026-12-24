# Third-party notices

The framework code is licensed under GPL-3.0-only. The following components remain under their own licenses. The distribution includes the applicable texts in [licenses](licenses/) and under META-INF/licenses in the mod JAR.

| Component | Origin and license | Distribution |
| --- | --- | --- |
| LWJGL 3.4.1 | [LWJGL](https://github.com/LWJGL/lwjgl3/tree/3.4.1), BSD-3-Clause | Vulkan and shaderc Java bindings from Maven Central. Core, GLFW and OpenGL come from the game. |
| shaderc | [Google](https://github.com/google/shaderc/tree/301b4ede53d59b68bf55f95bb26412d9233c8187), Apache-2.0 | Unmodified x64 DLL from lwjgl-shaderc 3.4.1 natives-windows. |
| glslang | [Khronos](https://github.com/KhronosGroup/glslang/tree/f0bd0257c308b9a26562c1a30c4748a0219cc951), BSD, MIT and Apache-2.0 notices | Part of the shader compiler. See glslang-LICENSE.txt for individual files and authors. |
| SPIRV-Tools and SPIRV-Headers | [Tools](https://github.com/KhronosGroup/SPIRV-Tools/tree/fbe4f3ad913c44fe8700545f8ffe35d1382b7093) and [headers](https://github.com/KhronosGroup/SPIRV-Headers/tree/04f10f650d514df88b76d25e83db360142c7b174), Apache-2.0 and permissive file-specific terms | Shader compiler dependencies. |
| FidelityFX Super Resolution 1.0.2 | [AMD](https://github.com/GPUOpen-Effects/FidelityFX-FSR/tree/a21ffb8f6c13233ba336352bdff293894c706575), MIT | Unmodified ffx_a.h and ffx_fsr1.h in the mod JAR. |

[Build inputs](tools/build.py) pin the external files by SHA-256. No game binaries, assets or stock shader sources are included. Project Zomboid is proprietary software of The Indie Stone and its licensors. Each user supplies a licensed installation subject to the [game terms](https://projectzomboid.com/terms/) and [modding policy](https://projectzomboid.com/blog/modding-policy/).

[ZombieBuddy 2.3.4](https://github.com/zed-0xff/ZombieBuddy/blob/v2.3.4/LICENSE.txt) is a separate MIT-licensed dependency, copyright (c) 2025 Andrey "Zed" Zaikin. Its bundled instrumentation libraries, including Byte Buddy, remain external. Java, Python, the platform Vulkan loader and the graphics driver are supplied separately.

## Sources for distributed dependencies

The release source ZIP contains the framework and its build scripts. The following upstream sources correspond to the externally built components used by the build.

* [LWJGL Vulkan Java sources](https://repo.maven.apache.org/maven2/org/lwjgl/lwjgl-vulkan/3.4.1/lwjgl-vulkan-3.4.1-sources.jar) and [shaderc Java sources](https://repo.maven.apache.org/maven2/org/lwjgl/lwjgl-shaderc/3.4.1/lwjgl-shaderc-3.4.1-sources.jar) come from Maven Central. See the [LWJGL build tree](https://github.com/LWJGL/lwjgl3/tree/3.4.1) for the generator and build instructions.
* The native compiler revision comes from the DLL's .git metadata in the LWJGL native archive. The links above use its [dependency manifest](https://github.com/google/shaderc/blob/301b4ede53d59b68bf55f95bb26412d9233c8187/DEPS). Refer to the [compiler build instructions](https://github.com/google/shaderc/blob/301b4ede53d59b68bf55f95bb26412d9233c8187/README.md) for generating a library from source.
* The FSR header files are shipped as source inside the JAR. The build obtains them directly from the pinned AMD tree.
