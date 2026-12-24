// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Standalone Vulkan owner: two asynchronous slots, no window/context/GL interop. */
public final class FoundationDevice implements AutoCloseable {
  static final long MEMORY_LIMIT = 192L * 1024 * 1024;
  final Thread owner = Thread.currentThread();
  final FoundationQueue inbox;
  VkInstance instance;
  VkDevice device;
  VkPhysicalDevice physical;
  VkQueue queue;
  long pool, allocated, peakBytes, submitted, completed;
  int family, uniformStride, requestedDepthFormat;
  boolean nativeClipDepth;
  private boolean closed, poisoned, borrowed;
  private String name;
  private int maxOutstanding;
  final Slot[] slots = new Slot[2];
  FoundationRaster raster;
  final Map<String, FoundationResources.Resource> resources = new LinkedHashMap<>();
  final Map<String, Long> generations = new HashMap<>();
  final List<FoundationResources.Resource> retired = new ArrayList<>();
  final List<Runnable> idleCleanup = new ArrayList<>();

  void afterIdle(Runnable cleanup) {
    owner();
    idleCleanup.add(cleanup);
  }

  public record Stats(
      long submitted,
      long completed,
      int live,
      int retired,
      long bytes,
      long peakBytes,
      int pending,
      int maxOutstanding) {}

  public FoundationDevice(FoundationQueue inbox) {
    this(inbox, 0);
  }

  FoundationDevice(FoundationQueue inbox, int depthFormat) {
    ItemMigrationSafety.requireGpuAllowed();
    if (depthFormat != 0
        && depthFormat != VK_FORMAT_D16_UNORM
        && depthFormat != VK_FORMAT_D32_SFLOAT)
      throw new IllegalArgumentException("Unsupported depth contract");
    requestedDepthFormat = depthFormat;
    this.inbox = Objects.requireNonNull(inbox);
    VulkanRuntime.configure();
    try (MemoryStack s = MemoryStack.stackPush()) {
      var ptr = s.mallocPointer(1);
      var count = s.ints(0);
      var app =
          VkApplicationInfo.calloc(s)
              .sType$Default()
              .pApplicationName(s.UTF8("PZ Vulkan independent resources"))
              .apiVersion(VK_API_VERSION_1_0);
      var info = VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
      VulkanRuntime.instanceInfo(info, s);
      if (Boolean.getBoolean("pz.vulkan.foundationValidation"))
        info.ppEnabledLayerNames(s.pointers(s.UTF8("VK_LAYER_KHRONOS_validation")));
      check(vkCreateInstance(info, null, ptr), "instance");
      instance = new VkInstance(ptr.get(0), info);
      check(vkEnumeratePhysicalDevices(instance, count, null), "devices");
      var devices = s.mallocPointer(count.get(0));
      check(vkEnumeratePhysicalDevices(instance, count, devices), "devices");
      int best = -1;
      family = -1;
      for (int i = 0; i < devices.remaining(); i++) {
        var p = new VkPhysicalDevice(devices.get(i), instance);
        var props = VkPhysicalDeviceProperties.calloc(s);
        vkGetPhysicalDeviceProperties(p, props);
        vkGetPhysicalDeviceQueueFamilyProperties(p, count, null);
        var families = VkQueueFamilyProperties.calloc(count.get(0), s);
        vkGetPhysicalDeviceQueueFamilyProperties(p, count, families);
        for (int f = 0; f < families.remaining(); f++)
          if (families.get(f).queueCount() > 0
              && (families.get(f).queueFlags() & VK_QUEUE_GRAPHICS_BIT) != 0) {
            int score = props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU ? 2 : 1;
            if (score > best) {
              best = score;
              physical = p;
              family = f;
              name = props.deviceNameString();
            }
            break;
          }
      }
      if (physical == null) throw new IllegalStateException("No Vulkan graphics device");
      var props = VkPhysicalDeviceProperties.calloc(s);
      vkGetPhysicalDeviceProperties(physical, props);
      if (Integer.toUnsignedLong(props.limits().maxUniformBufferRange()) < PARAM_FLOATS * 4)
        throw new IllegalStateException("Model uniform range unsupported");
      uniformStride =
          (int) align(PARAM_FLOATS * 4, props.limits().minUniformBufferOffsetAlignment());
      var queues =
          VkDeviceQueueCreateInfo.calloc(1, s)
              .sType$Default()
              .queueFamilyIndex(family)
              .pQueuePriorities(s.floats(1));
      var dc = VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(queues);
      VulkanRuntime.deviceInfo(dc, physical, s);
      check(vkCreateDevice(physical, dc, null, ptr), "device");
      device = new VkDevice(ptr.get(0), physical, dc);
      vkGetDeviceQueue(device, family, 0, ptr);
      queue = new VkQueue(ptr.get(0), device);
      var out = s.mallocLong(1);
      check(
          vkCreateCommandPool(
              device,
              VkCommandPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .queueFamilyIndex(family)
                  .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT),
              null,
              out),
          "command pool");
      pool = out.get(0);
      nativeClipDepth = device.getCapabilities().VK_EXT_depth_clip_control;
      raster = new FoundationRaster(this);
      for (int i = 0; i < slots.length; i++) slots[i] = new Slot();
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  public String name() {
    return name;
  }

  /**
   * Migration host lends its Vulkan device on the SAME queue/owner thread. No GL objects enter the
   * foundation.
   */
  FoundationDevice(
      FoundationQueue inbox,
      VkPhysicalDevice physical,
      VkDevice device,
      VkQueue queue,
      int family) {
    this(inbox, physical, device, queue, family, 0);
  }

  FoundationDevice(
      FoundationQueue inbox,
      VkPhysicalDevice physical,
      VkDevice device,
      VkQueue queue,
      int family,
      int depthFormat) {
    ItemMigrationSafety.requireGpuAllowed();
    if (depthFormat != 0
        && depthFormat != VK_FORMAT_D16_UNORM
        && depthFormat != VK_FORMAT_D32_SFLOAT)
      throw new IllegalArgumentException("Unsupported depth contract");
    requestedDepthFormat = depthFormat;
    this.inbox = Objects.requireNonNull(inbox);
    this.physical = physical;
    this.device = device;
    this.queue = queue;
    this.family = family;
    borrowed = true;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var props = VkPhysicalDeviceProperties.calloc(s);
      vkGetPhysicalDeviceProperties(physical, props);
      name = props.deviceNameString();
      if (Integer.toUnsignedLong(props.limits().maxUniformBufferRange()) < PARAM_FLOATS * 4)
        throw new IllegalStateException("Uniform range unsupported");
      uniformStride =
          (int) align(PARAM_FLOATS * 4, props.limits().minUniformBufferOffsetAlignment());
      var out = s.mallocLong(1);
      check(
          vkCreateCommandPool(
              device,
              VkCommandPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .queueFamilyIndex(family)
                  .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT),
              null,
              out),
          "borrowed pool");
      pool = out.get(0);
      // The module's VulkanRuntime enables the feature when enabling this extension.
      // A device created earlier by the baseline does not advertise the enabled extension.
      nativeClipDepth = device.getCapabilities().VK_EXT_depth_clip_control;
      raster = new FoundationRaster(this);
      for (int i = 0; i < slots.length; i++) slots[i] = new Slot();
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Vulkan render owner changed");
    if (closed) throw new IllegalStateException("Device closed");
  }

  static void check(int code, String op) {
    if (code != VK_SUCCESS)
      throw new IllegalStateException("Foundation " + op + ": VkResult " + code);
  }

  static long align(long n, long a) {
    return (n + a - 1) / a * a;
  }

  long allocate(VkMemoryRequirements req, int flags) {
    if (req.size() > MEMORY_LIMIT - allocated) throw new Capacity("GPU allocation budget");
    try (MemoryStack s = MemoryStack.stackPush()) {
      var mem = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(physical, mem);
      for (int i = 0; i < mem.memoryTypeCount(); i++)
        if ((req.memoryTypeBits() & (1 << i)) != 0
            && (mem.memoryTypes(i).propertyFlags() & flags) == flags) {
          var out = s.mallocLong(1);
          check(
              vkAllocateMemory(
                  device,
                  VkMemoryAllocateInfo.calloc(s)
                      .sType$Default()
                      .allocationSize(req.size())
                      .memoryTypeIndex(i),
                  null,
                  out),
              "memory");
          allocated += req.size();
          peakBytes = Math.max(peakBytes, allocated);
          return out.get(0);
        }
      throw new IllegalStateException("Required Vulkan memory type unavailable: " + flags);
    }
  }

  void free(long memory, long size) {
    if (memory != 0) {
      vkFreeMemory(device, memory, null);
      allocated -= size;
    }
  }

  static final class Capacity extends IllegalArgumentException {
    Capacity(String s) {
      super(s);
    }
  }

  final class Slot implements AutoCloseable {
    VkCommandBuffer cmd;
    long fence, serial, materialSet;
    boolean active;
    FoundationQueue.Ticket ticket;
    FoundationResources.Buffer upload, uniform;

    Slot() {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var ptr = s.mallocPointer(1);
        check(
            vkAllocateCommandBuffers(
                device,
                VkCommandBufferAllocateInfo.calloc(s)
                    .sType$Default()
                    .commandPool(pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1),
                ptr),
            "frame commands");
        cmd = new VkCommandBuffer(ptr.get(0), device);
        var out = s.mallocLong(1);
        check(
            vkCreateFence(
                device,
                VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
                null,
                out),
            "frame fence");
        fence = out.get(0);
        upload =
            new FoundationResources.Buffer(
                FoundationDevice.this, MAX_UPLOAD, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
        uniform =
            new FoundationResources.Buffer(
                FoundationDevice.this,
                uniformStride * MAX_DRAWS,
                VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                true);
        materialSet = raster.materialSet(uniform);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (upload != null) {
        upload.close();
        upload = null;
      }
      if (uniform != null) {
        uniform.close();
        uniform = null;
      }
      if (fence != 0) {
        vkDestroyFence(device, fence, null);
        fence = 0;
      }
    }
  }

  public Stats stats() {
    owner();
    return new Stats(
        submitted,
        completed,
        resources.size(),
        retired.size(),
        allocated,
        peakBytes,
        inbox.pending(),
        maxOutstanding);
  }

  public void poll() {
    owner();
    if (poisoned) throw new IllegalStateException("Device faulted");
    for (Slot slot : slots)
      if (slot != null && slot.active) {
        int status = vkGetFenceStatus(device, slot.fence);
        if (status == VK_NOT_READY) continue;
        check(status, "frame completion");
        finish(slot);
      }
    collect();
  }

  private void finish(Slot slot) {
    completed = Math.max(completed, slot.serial);
    slot.active = false;
    slot.ticket.status = FoundationQueue.Status.COMPLETE;
    slot.ticket = null;
  }

  private void collect() {
    retired.removeIf(
        r -> {
          if (r.lastUse <= completed) {
            r.close();
            return true;
          }
          return false;
        });
  }

  /** Nonblocking admission: returns false when both slots are in use, or queue is empty. */
  public boolean pump() {
    owner();
    if (poisoned) throw new IllegalStateException("Device faulted");
    Slot slot = null;
    for (Slot s : slots)
      if (!s.active) {
        slot = s;
        break;
      }
    if (slot == null) {
      poll();
      for (Slot s : slots)
        if (!s.active) {
          slot = s;
          break;
        }
    }
    if (slot == null) return false;
    FoundationQueue.Job job = inbox.take();
    if (job == null) return false;
    execute(slot, job);
    return true;
  }

  private void execute(Slot slot, FoundationQueue.Job job) {
    var frame = job.frame();
    var next = new LinkedHashMap<>(resources);
    var nextGenerations = new HashMap<>(generations);
    var created = new ArrayList<FoundationResources.Resource>();
    var removed = new ArrayList<FoundationResources.Resource>();
    long serial = submitted + 1;
    boolean recording = false;
    try (MemoryStack s = MemoryStack.stackPush()) {
      // Validate the entire transaction before any GPU allocation or command recording.
      var kinds = new HashMap<String, FoundationResources.Meta>();
      for (var e : resources.entrySet()) kinds.put(e.getKey(), e.getValue().meta);
      var changed = new HashSet<String>();
      for (Change c : frame.changes) {
        String key = c.ref().key();
        if (!changed.add(key)) throw new IllegalArgumentException("Duplicate asset change");
        if (c instanceof Delete) {
          var current = kinds.get(key);
          if (current == null || !current.ref().equals(c.ref()))
            throw new IllegalArgumentException("Stale delete");
          kinds.remove(key);
        } else {
          if (c.ref().generation() <= nextGenerations.getOrDefault(key, 0L))
            throw new IllegalArgumentException("Stale resource generation");
          nextGenerations.put(key, c.ref().generation());
          kinds.put(key, FoundationResources.meta(c));
        }
      }
      if (kinds.size() > 256 || nextGenerations.size() > 4096)
        throw new Capacity("Resource key budget");
      var readyTargets = new HashSet<Ref>();
      for (var r : resources.values())
        if (r instanceof FoundationResources.Target t && t.ready) readyTargets.add(t.ref());
      var certified = new HashSet<Ref>();
      for (var r : resources.values())
        if (r instanceof FoundationResources.Target t
            && t.spriteCutout
            && !changed.contains(t.ref().key())) certified.add(t.ref());
      for (Pass p : frame.passes) {
        var destination = require(kinds, p.target(), Kind.TARGET);
        if (p.load() && !readyTargets.contains(p.target()))
          throw new IllegalArgumentException("Uninitialized load destination");
        if (p.sprite() != null) {
          var source = require(kinds, p.sprite().source(), Kind.TARGET);
          if (!certified.contains(source.ref()) || !readyTargets.contains(source.ref()))
            throw new IllegalArgumentException("Unqualified/stale sprite image");
          if (!raster.sampledDepth) throw new IllegalArgumentException("Sampled depth unavailable");
        }
        certified.remove(p.target());
        if (p.crop() != null) {
          var source = require(kinds, p.crop().source(), Kind.TARGET);
          if (!readyTargets.contains(p.crop().source())
              || (long) p.crop().x() + destination.width() > source.width()
              || (long) p.crop().y() + destination.height() > source.height())
            throw new IllegalArgumentException("Uninitialized or out-of-bounds crop");
        }
        for (Draw d : p.draws()) {
          var m = require(kinds, d.mesh(), Kind.MESH);
          if ((long) d.first() + d.count() > m.vertices())
            throw new IllegalArgumentException("Mesh draw out of bounds");
          for (Ref image : new Ref[] {d.image(), d.mask()})
            if (image != null) {
              require(kinds, image, image.kind());
              if (image.kind() == Kind.TARGET
                  && (image.equals(p.target()) || !readyTargets.contains(image)))
                throw new IllegalArgumentException("Feedback or uninitialized target sample");
            }
        }
        readyTargets.add(p.target());
      }
      for (Change c : frame.changes) {
        String key = c.ref().key();
        var old = next.remove(key);
        if (old != null) removed.add(old);
        if (!(c instanceof Delete)) {
          var r = FoundationResources.create(this, c);
          created.add(r);
          next.put(key, r);
        }
      }
      // Compilation/descriptor preparation also happens before submitting any commands.
      for (Pass p : frame.passes) {
        for (Draw d : p.draws()) raster.pipeline(d.state());
        if (p.sprite() != null) raster.prepareSprite();
      }
      check(vkResetCommandBuffer(slot.cmd, 0), "reset commands");
      check(
          vkBeginCommandBuffer(
              slot.cmd,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "begin commands");
      recording = true;
      slot.upload.mapped.clear();
      for (var r : created) {
        r.upload(slot.cmd, slot.upload);
        r.lastUse = serial;
      }
      int drawIndex = 0;
      var used = new HashSet<FoundationResources.Resource>();
      for (Pass p : frame.passes) {
        var target = (FoundationResources.Target) next.get(p.target().key());
        used.add(target);
        if (p.crop() != null) {
          used.add(next.get(p.crop().source().key()));
          FoundationTargetCopy.record(slot.cmd, p, next);
          continue;
        }
        if (p.sprite() != null) {
          var source = (FoundationResources.Target) next.get(p.sprite().source().key());
          used.add(source);
          raster.sprites.record(slot.cmd, target, source, p.sprite().x(), p.sprite().y());
          continue;
        }
        for (Draw d : p.draws()) {
          used.add(next.get(d.mesh().key()));
          used.add(next.get(d.image().key()));
          if (d.mask() != null) used.add(next.get(d.mask().key()));
        }
        drawIndex = raster.record(slot, p, next, drawIndex);
      }
      check(vkEndCommandBuffer(slot.cmd), "end commands");
      check(vkResetFences(device, slot.fence), "reset fence");
      check(
          vkQueueSubmit(
              queue,
              VkSubmitInfo.calloc(s)
                  .sType$Default()
                  .pCommandBuffers(s.pointers(slot.cmd.address())),
              slot.fence),
          "submit");
      submitted = serial;
      slot.serial = serial;
      slot.active = true;
      slot.ticket = job.ticket();
      job.ticket().serial = serial;
      job.ticket().status = FoundationQueue.Status.SUBMITTED;
      int outstanding = 0;
      for (Slot f : slots) if (f != null && f.active) outstanding++;
      maxOutstanding = Math.max(maxOutstanding, outstanding);
      for (var r : used) r.lastUse = serial;
      for (Pass p : frame.passes) {
        var t = (FoundationResources.Target) next.get(p.target().key());
        t.ready = true;
        t.spriteCutout = false;
        t.contentVersion++;
      }
      resources.clear();
      resources.putAll(next);
      generations.clear();
      generations.putAll(nextGenerations);
      retired.addAll(removed);
      collect();
    } catch (Throwable e) {
      job.ticket().reject(e);
      if (recording || !(e instanceof IllegalArgumentException)) {
        poisoned = true;
        inbox.close();
      } // Never resume after a driver/recording error with uncertain state.
      for (var r : created) if (!recording) r.close();
      if (recording) {
        for (var r : created) retired.add(r);
        throw e;
      }
      if (poisoned) throw e;
    }
  }

  private static FoundationResources.Meta require(
      Map<String, FoundationResources.Meta> known, Ref ref, Kind kind) {
    var c = known.get(ref.key());
    if (c == null || !c.ref().equals(ref) || ref.kind() != kind)
      throw new IllegalArgumentException("Unknown or stale reference " + ref);
    return c;
  }

  /** Explicit bounded wait for shutdown/tests, never used by the normal pump. */
  public void awaitIdle() {
    owner();
    if (poisoned) throw new IllegalStateException("Device faulted");
    try (MemoryStack s = MemoryStack.stackPush()) {
      for (Slot slot : slots)
        if (slot != null && slot.active) {
          check(vkWaitForFences(device, slot.fence, true, 5_000_000_000L), "idle fence");
          finish(slot);
        }
    } catch (Throwable e) {
      poisoned = true;
      inbox.close();
      throw e;
    }
    collect();
  }

  /** Wait only for the oldest command slot when admission requires its reuse. */
  void awaitOne() {
    owner();
    poll();
    Slot oldest = null;
    for (Slot slot : slots)
      if (slot != null && slot.active && (oldest == null || slot.serial < oldest.serial))
        oldest = slot;
    if (oldest == null) return;
    try (MemoryStack stack = MemoryStack.stackPush()) {
      check(vkWaitForFences(device, oldest.fence, true, 5_000_000_000L), "capacity fence");
      finish(oldest);
      collect();
    } catch (Throwable e) {
      poisoned = true;
      inbox.close();
      throw e;
    }
  }

  public void close() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Vulkan close must run on owner");
    if (closed) return;
    inbox.close();
    if (device != null) {
      // Teardown only. No device/queue idle occurs during normal frame processing.
      check(vkDeviceWaitIdle(device), "shutdown idle");
      for (Runnable cleanup : idleCleanup) cleanup.run();
      idleCleanup.clear();
      for (Slot slot : slots) if (slot != null && slot.active) finish(slot);
      for (var r : resources.values()) r.close();
      resources.clear();
      for (var r : retired) r.close();
      retired.clear();
      for (Slot slot : slots) if (slot != null) slot.close();
      if (raster != null) {
        raster.close();
        raster = null;
      }
      if (pool != 0) vkDestroyCommandPool(device, pool, null);
      if (!borrowed) vkDestroyDevice(device, null);
      device = null;
    }
    if (instance != null) {
      vkDestroyInstance(instance, null);
      instance = null;
    }
    closed = true;
  }
}
