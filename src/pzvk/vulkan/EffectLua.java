// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;
import se.krka.kahlua.vm.*;
import zombie.Lua.LuaManager;

/** Minimal table boundary. No Java object/resource handles are exposed to consumers. */
public final class EffectLua {
  public static void install() {
    Effects.REGISTRY.reset();
    Effects.RESOURCES.reset();
    KahluaTable api = table();
    api.rawset(
        "call",
        (JavaFunction)
            (frame, count) -> {
              try {
                String op = (String) frame.get(0);
                Object data = count > 1 ? frame.get(1) : null;
                return frame.push(Boolean.TRUE, dispatch(op, data));
              } catch (Exception e) {
                return frame.push(
                    Boolean.FALSE, e.getMessage() == null ? e.toString() : e.getMessage());
              }
            });
    LuaManager.env.rawset("PZVKNative", api);
  }

  static KahluaTable table() {
    return LuaManager.platform.newTable();
  }

  static String text(KahluaTable t, String key, String fallback) {
    Object v = t.rawget(key);
    if (v == null) return fallback;
    if (!(v instanceof String)) throw new IllegalArgumentException(key + " must be text");
    return (String) v;
  }

  static double number(KahluaTable t, String key, double fallback) {
    Object v = t.rawget(key);
    if (v == null) return fallback;
    if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue()))
      throw new IllegalArgumentException(key + " must be a finite number");
    return ((Number) v).doubleValue();
  }

  static boolean bool(KahluaTable t, String key) {
    Object v = t.rawget(key);
    if (!(v instanceof Boolean)) throw new IllegalArgumentException(key + " must be boolean");
    return (Boolean) v;
  }

  private static Object dispatch(String op, Object arg) {
    var r = Effects.REGISTRY;
    if (op.equals("capabilities")) {
      var caps = pzvk.vulkan.api.WorldAccess.capabilities();
      var t = table();
      t.rawset("apiVersion", 3.0);
      t.rawset("frameworkVersion", "0.23.11");
      t.rawset("upscaling", "FSR 1 EASU + RCAS");
      t.rawset("postProcessing", caps.worldColor());
      t.rawset("managedResources", true);
      t.rawset("resourceRendering", System.getProperty("os.name", "").startsWith("Windows"));
      t.rawset("worldColor", caps.worldColor());
      t.rawset("worldDepth", caps.worldDepth());
      t.rawset("frameHistory", caps.frameHistory());
      t.rawset("historyFrames", 1.0);
      t.rawset("multiPass", caps.multiPass());
      t.rawset("managedBatches", caps.managedBatches());
      t.rawset("maxPasses", 4.0);
      t.rawset("targetDepth", true);
      t.rawset("maxBindings", 4.0);
      t.rawset("maxResources", 64.0);
      t.rawset("maxTargetPixels", 1048576.0);
      t.rawset("maxEffects", 8.0);
      t.rawset("maxParameters", 16.0);
      t.rawset("status", Effects.status());
      t.rawset("detail", caps.detail());
      return t;
    }
    if (op.equals("diagnostics")) {
      var d = pzvk.vulkan.api.WorldAccess.diagnostics();
      var t = table();
      var a = d.assets();
      t.rawset("effects", d.effects());
      t.rawset("detail", d.capabilities().detail());
      t.rawset("upscaling", Upscaling.status());
      t.rawset("worldColor", d.capabilities().worldColor());
      t.rawset("worldDepth", d.capabilities().worldDepth());
      t.rawset("frameHistory", d.capabilities().frameHistory());
      t.rawset("historyReady", d.historyReady());
      t.rawset("historyFrames", (double) d.historyFrames());
      t.rawset("tileSharedBytes", (double) a.tileSharedBytes());
      t.rawset("tileSharedResults", (double) a.tileSharedResults());
      t.rawset("modelTargetBytes", (double) a.modelTargetBytes());
      t.rawset("compositionBuffers", (double) a.compositionBuffers());
      t.rawset("effectBuffers", (double) a.effectBuffers());
      return t;
    }
    if (!(arg instanceof KahluaTable t))
      throw new IllegalArgumentException("Expected named arguments");
    if (op.startsWith("vk.")) return ResourceLua.dispatch(op, t);
    String key = text(t, "key", "");
    switch (op) {
      case "register":
        {
          List<EffectRegistry.Parameter> parameters = new ArrayList<>();
          Object raw = t.rawget("parameters");
          if (raw instanceof KahluaTable p) {
            if (p.len() > 16) throw new IllegalArgumentException("At most 16 parameters");
            for (int i = 1; i <= p.len(); i++) {
              Object item = p.rawget((double) i);
              if (!(item instanceof KahluaTable value))
                throw new IllegalArgumentException("Parameter must be a table");
              parameters.add(
                  new EffectRegistry.Parameter(
                      text(value, "id", null),
                      (float) number(value, "default", 0),
                      (float) number(value, "min", 0),
                      (float) number(value, "max", 1)));
            }
          }
          List<String> sources = new ArrayList<>();
          Object passes = t.rawget("passes");
          if (passes instanceof KahluaTable list) {
            if (list.len() < 1 || list.len() > 4)
              throw new IllegalArgumentException("passes needs 1..4 entries");
            for (int i = 1; i <= list.len(); i++) {
              Object item = list.rawget((double) i);
              if (!(item instanceof KahluaTable pass))
                throw new IllegalArgumentException("Each pass must be a table");
              sources.add(text(pass, "source", null));
            }
          } else sources.add(text(t, "source", null));
          return r.register(
              new EffectRegistry.Definition(
                  text(t, "modId", null),
                  text(t, "id", null),
                  text(t, "name", "Shader"),
                  text(t, "category", "effect"),
                  (int) number(t, "order", 0),
                  sources,
                  parameters));
        }
      case "bind":
        r.bind(
            key,
            ResourceLua.integer(t, "slot", -1, 0, 3),
            text(t, "handle", null),
            Effects.RESOURCES);
        return true;
      case "enable":
        r.enable(key, bool(t, "enabled"));
        return Boolean.TRUE;
      case "parameter":
        r.parameter(key, text(t, "name", null), (float) number(t, "value", 0));
        return Boolean.TRUE;
      case "modelPixels":
        RenderSettings.pixelModels(bool(t, "enabled"));
        return Boolean.TRUE;
      case "upscaling":
        Upscaling.configure(text(t, "quality", "off"), (float) number(t, "sharpness", .2));
        return Boolean.TRUE;
      case "master":
        r.master(bool(t, "enabled"));
        return Boolean.TRUE;
      case "unregister":
        r.unregister(key);
        return Boolean.TRUE;
      case "unregisterMod":
        r.unregisterMod(text(t, "modId", null));
        Effects.RESOURCES.releaseMod(text(t, "modId", null));
        return Boolean.TRUE;
      case "status":
        {
          var s = r.status(key);
          var out = table();
          out.rawset("key", s.key());
          out.rawset("category", s.category());
          out.rawset("enabled", s.enabled());
          out.rawset("state", s.state());
          out.rawset("error", s.error());
          return out;
        }
      default:
        throw new IllegalArgumentException("Unknown API operation: " + op);
    }
  }

  private EffectLua() {}
}
