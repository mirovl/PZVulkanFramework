// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Process loader selection precedes the first reference to VK. No window-system dependency. */
public final class VulkanRuntime {
  public static final String ENUMERATION = "VK_KHR_portability_enumeration",
      SUBSET = "VK_KHR_portability_subset",
      PROPERTIES = "VK_KHR_get_physical_device_properties2";

  public static void configure() {
    if (Platform.get() != Platform.WINDOWS
        || Platform.getArchitecture() != Platform.Architecture.X64)
      throw new UnsupportedOperationException("Vulkan requires Windows x64");
  }

  static Set<String> instanceExtensions(MemoryStack s) {
    var n = s.ints(0);
    check(
        vkEnumerateInstanceExtensionProperties((ByteBuffer) null, n, null), "instance extensions");
    // Driver inventories can exceed the default LWJGL thread stack.
    try (var p = VkExtensionProperties.calloc(n.get(0))) {
      check(vkEnumerateInstanceExtensionProperties((ByteBuffer) null, n, p), "instance extensions");
      var set = new HashSet<String>();
      p.limit(n.get(0));
      for (var e : p) set.add(e.extensionNameString());
      return set;
    }
  }

  static Set<String> deviceExtensions(VkPhysicalDevice d, MemoryStack s) {
    var n = s.ints(0);
    check(vkEnumerateDeviceExtensionProperties(d, (ByteBuffer) null, n, null), "device extensions");
    // Driver inventories can exceed the default LWJGL thread stack.
    try (var p = VkExtensionProperties.calloc(n.get(0))) {
      check(vkEnumerateDeviceExtensionProperties(d, (ByteBuffer) null, n, p), "device extensions");
      var set = new HashSet<String>();
      p.limit(n.get(0));
      for (var e : p) set.add(e.extensionNameString());
      return set;
    }
  }

  public static List<String> instanceNames(Set<String> available, String... required) {
    var names = new LinkedHashSet<String>(List.of(required));
    if (available.contains(ENUMERATION)) {
      names.add(ENUMERATION);
      names.add(PROPERTIES);
    }
    for (var name : names)
      if (!available.contains(name))
        throw new IllegalStateException("Missing Vulkan instance extension: " + name);
    return List.copyOf(names);
  }

  public static List<String> deviceNames(Set<String> available, String... required) {
    var names = new LinkedHashSet<String>(List.of(required));
    if (available.contains(SUBSET)) names.add(SUBSET);
    for (var name : names)
      if (!available.contains(name))
        throw new IllegalStateException("Missing Vulkan device extension: " + name);
    return List.copyOf(names);
  }

  static PointerBuffer pointers(MemoryStack s, List<String> names) {
    if (names.isEmpty()) return null;
    var p = s.mallocPointer(names.size());
    for (String name : names) p.put(s.UTF8(name));
    return p.flip();
  }

  // Stage 3 alone opts into native clip depth. Other renderers keep their pipelines.
  static void instanceInfo(VkInstanceCreateInfo info, MemoryStack s, String... required) {
    var available = instanceExtensions(s);
    var names = new ArrayList<>(instanceNames(available, required));
    if (Boolean.getBoolean("pz.vulkan.stage3Validation")
        && available.contains(PROPERTIES)
        && !names.contains(PROPERTIES)) names.add(PROPERTIES);
    info.ppEnabledExtensionNames(pointers(s, names));
    if (names.contains(ENUMERATION)) info.flags(info.flags() | 1);
  }

  static void deviceInfo(
      VkDeviceCreateInfo info, VkPhysicalDevice physical, MemoryStack s, String... required) {
    var available = deviceExtensions(physical, s);
    var names = new ArrayList<>(deviceNames(available, required));
    String clip = EXTDepthClipControl.VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME;
    var capabilities = physical.getInstance().getCapabilities();
    if (Boolean.getBoolean("pz.vulkan.stage3Validation")
        && !Boolean.getBoolean("pz.vulkan.disableNativeClip")
        && available.contains(clip)
        && (capabilities.Vulkan11 || capabilities.VK_KHR_get_physical_device_properties2)) {
      var feature = VkPhysicalDeviceDepthClipControlFeaturesEXT.calloc(s).sType$Default();
      var query = VkPhysicalDeviceFeatures2.calloc(s).sType$Default().pNext(feature);
      if (capabilities.Vulkan11) VK11.vkGetPhysicalDeviceFeatures2(physical, query);
      else KHRGetPhysicalDeviceProperties2.vkGetPhysicalDeviceFeatures2KHR(physical, query);
      if (feature.depthClipControl()) {
        if (!names.contains(clip)) names.add(clip);
        feature.pNext(info.pNext());
        info.pNext(feature);
      }
    }
    info.ppEnabledExtensionNames(pointers(s, names));
  }

  private VulkanRuntime() {}
}
