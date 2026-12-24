// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.system.windows.User32.*;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.KHRWin32Surface.*;

import java.nio.*;
import org.lwjgl.system.*;
import org.lwjgl.system.windows.*;
import org.lwjgl.vulkan.*;

/** Input-transparent Vulkan surface owned by the game. Never assigns Vulkan to the WGL window. */
public final class WindowsSurface implements VulkanPresenter.SurfaceFactory, AutoCloseable {
  private static final long SHOW_WINDOW_ASYNC = resolveShowWindowAsync();
  private final Thread owner = Thread.currentThread();
  private long hwnd, module;
  private WindowProc callback;
  private String className;
  private boolean shown;
  private int width, height;
  private long dpiContext;
  private final long parent;
  private final boolean ownedOutput;
  private int screenX = Integer.MIN_VALUE, screenY = Integer.MIN_VALUE;

  public WindowsSurface(long parent, int w, int h) {
    this(parent, w, h, false);
  }

  /** World output uses an owned top-level surface, outside the WGL parent's child clipping. */
  public WindowsSurface(long parent, int w, int h, boolean ownedOutput) {
    this.parent = parent;
    this.ownedOutput = ownedOutput;
    dpiContext = GetWindowDpiAwarenessContext(parent);
    long previous = SetThreadDpiAwarenessContext(dpiContext);
    try (MemoryStack s = MemoryStack.stackPush()) {
      module = WinBase.GetModuleHandle(null, (ByteBuffer) null);
      className = "PZVulkanSurface_" + Long.toHexString(System.nanoTime());
      callback =
          WindowProc.create(
              (window, message, wp, lp) ->
                  message == WM_NCHITTEST
                      ? HTTRANSPARENT
                      : message == WM_ERASEBKGND ? 1 : DefWindowProc(window, message, wp, lp));
      WNDCLASSEX wc =
          WNDCLASSEX
              .calloc(s)
              .cbSize(WNDCLASSEX.SIZEOF)
              .lpfnWndProc(callback)
              .hInstance(module)
              .lpszClassName(s.UTF16(className));
      if (RegisterClassEx(null, wc) == 0)
        throw new IllegalStateException("RegisterClassEx: " + WinBase.GetLastError());
      // Disabled windows never take input/focus; avoid cross-thread parent notifications.
      hwnd =
          CreateWindowEx(
              null,
              WS_EX_NOPARENTNOTIFY | WS_EX_NOACTIVATE | (ownedOutput ? WS_EX_TOOLWINDOW : 0),
              className,
              "PZ Vulkan output",
              (ownedOutput ? WS_POPUP : WS_CHILD) | WS_DISABLED,
              0,
              0,
              w,
              h,
              parent,
              0,
              module,
              0);
      if (hwnd == 0) throw new IllegalStateException("CreateWindowEx: " + WinBase.GetLastError());
      width = w;
      height = h;
    } catch (Throwable e) {
      close();
      throw e;
    } finally {
      if (previous != 0) SetThreadDpiAwarenessContext(previous);
    }
  }

  @Override
  public String[] extensions() {
    return new String[] {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_WIN32_SURFACE_EXTENSION_NAME};
  }

  @Override
  public long create(VkInstance instance) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      LongBuffer result = s.longs(0);
      VulkanPresenter.check(
          vkCreateWin32SurfaceKHR(
              instance,
              VkWin32SurfaceCreateInfoKHR.calloc(s).sType$Default().hinstance(module).hwnd(hwnd),
              null,
              result),
          "create Win32 Vulkan surface");
      return result.get(0);
    }
  }

  public void resize(int w, int h) {
    owner();
    if (ownedOutput) {
      position(w, h);
      return;
    }
    if (width == w && height == h) return;
    long previous = SetThreadDpiAwarenessContext(dpiContext);
    try {
      if (!SetWindowPos(null, hwnd, 0, 0, 0, w, h, SWP_NOACTIVATE | SWP_NOZORDER | SWP_NOCOPYBITS))
        throw new IllegalStateException("resize Vulkan child: " + WinBase.GetLastError());
      width = w;
      height = h;
    } finally {
      if (previous != 0) SetThreadDpiAwarenessContext(previous);
    }
  }

  public void show() {
    owner();
    // Drain older cross-thread hide requests before showing this frame. The cached flag
    // alone is not proof: ShowWindowAsync can hide a window after show() sets it true.
    pump();
    if (!IsWindowVisible(parent) || IsIconic(parent)) {
      hide();
      throw new UnsupportedOperationException("Vulkan output owner is not visible");
    }
    if (ownedOutput) position(width, height);
    if (!IsWindowVisible(hwnd)) {
      if (!SetWindowPos(
          null,
          hwnd,
          0,
          0,
          0,
          0,
          0,
          SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_NOZORDER | SWP_SHOWWINDOW))
        throw new UnsupportedOperationException(
            "Cannot show Vulkan output: " + WinBase.GetLastError());
    }
    shown = IsWindowVisible(hwnd);
    if (!shown) throw new UnsupportedOperationException("Vulkan output window remains hidden");
  }

  private void position(int w, int h) {
    long previous = SetThreadDpiAwarenessContext(dpiContext);
    try (MemoryStack stack = MemoryStack.stackPush()) {
      POINT point = POINT.calloc(stack);
      if (!ClientToScreen(parent, point))
        throw new IllegalStateException("Vulkan owner position unavailable");
      int x = point.x(), y = point.y();
      if (x == screenX && y == screenY && w == width && h == height) return;
      if (!SetWindowPos(null, hwnd, 0, x, y, w, h, SWP_NOACTIVATE | SWP_NOZORDER | SWP_NOCOPYBITS))
        throw new IllegalStateException("position Vulkan output: " + WinBase.GetLastError());
      screenX = x;
      screenY = y;
      width = w;
      height = h;
    } finally {
      if (previous != 0) SetThreadDpiAwarenessContext(previous);
    }
  }

  public void hide() {
    owner();
    if (IsWindowVisible(hwnd)) ShowWindow(hwnd, SW_HIDE);
    shown = false;
    pump();
  }

  /**
   * Hide from any thread without blocking. {@code ShowWindow} from a non-owner thread sends a
   * synchronous {@code WM_SHOWWINDOW} and can hard-freeze {@code MainScreenState.exit} while the
   * render thread owns the HWND (sound keeps playing; Windows marks not responding). Prefer {@code
   * ShowWindowAsync}; never fall back to sync {@code ShowWindow} off-thread.
   */
  public void forceHide() {
    if (hwnd == 0) {
      shown = false;
      return;
    }
    // On the render owner this must complete now, not enqueue a hide behind next show().
    if (Thread.currentThread() == owner) {
      hide();
      return;
    }
    if (SHOW_WINDOW_ASYNC != 0) JNI.callPI(hwnd, SW_HIDE, SHOW_WINDOW_ASYNC);
    shown = false;
  }

  public void pump() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      MSG msg = MSG.calloc(s);
      while (PeekMessage(msg, hwnd, 0, 0, PM_REMOVE)) {
        TranslateMessage(msg);
        DispatchMessage(msg);
      }
    }
  }

  boolean ownsCurrentThread() {
    return Thread.currentThread() == owner;
  }

  private void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Window owned by another thread");
  }

  @Override
  public void close() {
    owner();
    if (hwnd != 0) {
      ShowWindow(hwnd, SW_HIDE);
      DestroyWindow(null, hwnd);
      hwnd = 0;
    }
    if (className != null) {
      UnregisterClass(null, className, module);
      className = null;
    }
    if (callback != null) {
      callback.free();
      callback = null;
    }
  }

  private static long resolveShowWindowAsync() {
    try {
      return APIUtil.apiGetFunctionAddressOptional(User32.getLibrary(), "ShowWindowAsync");
    } catch (Throwable ignored) {
      return 0L;
    }
  }
}
