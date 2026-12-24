// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.ByteBuffer;

/** Real Vulkan triangle/depth/material/skinning renderer, reusable by future adapters. */
public final class SceneDevice implements AutoCloseable {
  private OffscreenContext context;
  private SceneGpu gpu;
  private final Thread owner = Thread.currentThread();

  public SceneDevice() {
    try {
      context = new OffscreenContext();
      gpu = new SceneGpu(context.device, context.physical);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  private void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Scene device owner changed");
  }

  public String name() {
    return context.name;
  }

  public void render(SceneFrame f) {
    owner();
    f.validate();
    gpu.resize(f.width, f.height);
    gpu.prepare(f);
    context.execute(c -> gpu.record(c, 0, f));
  }

  public ByteBuffer color() {
    owner();
    return gpu.colorPixels();
  }

  public ByteBuffer depth() {
    owner();
    return gpu.depthPixels();
  }

  public void close() {
    owner();
    if (context != null && context.device != null)
      org.lwjgl.vulkan.VK10.vkDeviceWaitIdle(context.device);
    if (gpu != null) {
      gpu.close();
      gpu = null;
    }
    if (context != null) {
      context.close();
      context = null;
    }
  }
}
