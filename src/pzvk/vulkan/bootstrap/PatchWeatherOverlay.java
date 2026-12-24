// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.iso.weather.fx.WeatherFxMask",
    methodName = "renderFxMask",
    strictMatch = true)
public final class PatchWeatherOverlay {
  @Patch.OnEnter
  public static void enter() {
    pzvk.vulkan.WorldEffects.queueBegin("rain-snow-weather");
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldEffects.queueEnd("rain-snow-weather");
  }
}
