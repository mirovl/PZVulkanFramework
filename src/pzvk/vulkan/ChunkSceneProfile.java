// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.util.Locale;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Optional bounded timestamps. Results are polled only after existing consumer fences; no WAIT_BIT,
 * glFinish, extra submit, or host image reads are introduced.
 */
final class ChunkSceneProfile implements AutoCloseable {
  static final boolean ENABLED = Boolean.getBoolean("pz.vulkan.sceneProfile");

  static final class Totals {
    long samples, dropped, cpuSamples;
    final double[] gl = new double[3], vk = new double[3], cpu = new double[4];

    String summary() {
      return String.format(
          Locale.ROOT,
          "profileSamples=%d dropped=%d GLgpuMs[pack=%.4f,waitSpan=%.4f,apply=%.4f]"
              + " VKgpuMs[import=%.4f,draw=%.4f,export=%.4f] cpuSamples=%d"
              + " CPUms[prepare=%.4f,pack=%.4f,submit=%.4f,apply=%.4f]",
          samples,
          dropped,
          gl[0] / Math.max(1, samples),
          gl[1] / Math.max(1, samples),
          gl[2] / Math.max(1, samples),
          vk[0] / Math.max(1, samples),
          vk[1] / Math.max(1, samples),
          vk[2] / Math.max(1, samples),
          cpuSamples,
          cpu[0] / Math.max(1, cpuSamples),
          cpu[1] / Math.max(1, cpuSamples),
          cpu[2] / Math.max(1, cpuSamples),
          cpu[3] / Math.max(1, cpuSamples));
    }
  }

  final ModelInterop context;
  final Totals totals;
  final int[] queries = new int[4];
  long pool;
  int bits;
  double period;
  boolean pending;

  ChunkSceneProfile(ModelInterop context, Totals totals) {
    this.context = context;
    this.totals = totals;
    try (var s = MemoryStack.stackPush()) {
      var count = s.mallocInt(1);
      vkGetPhysicalDeviceQueueFamilyProperties(context.physical, count, null);
      var families = VkQueueFamilyProperties.calloc(count.get(0), s);
      vkGetPhysicalDeviceQueueFamilyProperties(context.physical, count, families);
      bits = families.get(context.family).timestampValidBits();
      var properties = VkPhysicalDeviceProperties.calloc(s);
      vkGetPhysicalDeviceProperties(context.physical, properties);
      period = properties.limits().timestampPeriod();
      if (bits > 0) {
        var out = s.mallocLong(1);
        check(
            vkCreateQueryPool(
                context.device,
                VkQueryPoolCreateInfo.calloc(s)
                    .sType$Default()
                    .queryType(VK_QUERY_TYPE_TIMESTAMP)
                    .queryCount(4),
                null,
                out),
            "scene timestamp pool");
        pool = out.get(0);
      }
      for (int i = 0; i < 4; i++) queries[i] = glGenQueries();
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  void gl(int i) {
    glQueryCounter(queries[i], GL_TIMESTAMP);
    if (i == 3) pending = true;
  }

  void vk(VkCommandBuffer cmd, int i) {
    if (pool == 0) return;
    if (i == 0) vkCmdResetQueryPool(cmd, pool, 0, 4);
    vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool, i);
  }

  void collect() {
    if (!pending) return;
    pending = false;
    for (int q : queries)
      if (glGetQueryObjecti(q, GL_QUERY_RESULT_AVAILABLE) == 0) {
        totals.dropped++;
        return;
      }
    try (var s = MemoryStack.stackPush()) {
      var data = s.mallocLong(4);
      if (pool != 0
          && vkGetQueryPoolResults(context.device, pool, 0, 4, data, 8, VK_QUERY_RESULT_64_BIT)
              != VK_SUCCESS) {
        totals.dropped++;
        return;
      }
      long prev = glGetQueryObjectui64(queries[0], GL_QUERY_RESULT);
      for (int i = 0; i < 3; i++) {
        long next = glGetQueryObjectui64(queries[i + 1], GL_QUERY_RESULT);
        totals.gl[i] += (next - prev) / 1e6;
        prev = next;
        if (pool != 0) {
          long delta = data.get(i + 1) - data.get(i);
          if (bits < 64) delta &= (1L << bits) - 1;
          totals.vk[i] += delta * period / 1e6;
        }
      }
      totals.samples++;
    }
  }

  public void close() {
    for (int q : queries) if (q != 0) glDeleteQueries(q);
    if (pool != 0) vkDestroyQueryPool(context.device, pool, null);
    pool = 0;
  }
}
