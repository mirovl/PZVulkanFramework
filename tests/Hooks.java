// SPDX-License-Identifier: GPL-3.0-only
import java.lang.reflect.Parameter;
import java.util.*;
import me.zed_0xff.zombie_buddy.Patch;
import net.bytebuddy.jar.asm.*;
import pzvk.vulkan.PatchDiscovery;

/** Inspect the packaged mod without starting a game client or transforming game classes. */
public final class Hooks {
  private static boolean accepts(Class<?> advice, Type actual, boolean readOnly) {
    if (advice == Object.class && readOnly) return actual.getSort() != Type.VOID;
    if (Type.getType(advice).equals(actual)) return true;
    if (!readOnly || actual.getSort() != Type.OBJECT) return false;
    try {
      return advice.isAssignableFrom(
          Class.forName(actual.getClassName(), false, Hooks.class.getClassLoader()));
    } catch (ClassNotFoundException e) {
      throw new AssertionError(e);
    }
  }

  private static boolean compatible(Class<?> hook, String owner, int access, String descriptor) {
    Type[] params = Type.getArgumentTypes(descriptor);
    for (var method : hook.getDeclaredMethods()) {
      if (!method.isAnnotationPresent(Patch.OnEnter.class)
          && !method.isAnnotationPresent(Patch.OnExit.class)) continue;
      for (Parameter p : method.getParameters()) {
        var arg = p.getAnnotation(Patch.Argument.class);
        if (arg != null
            && (arg.value() >= params.length
                || !accepts(p.getType(), params[arg.value()], arg.readOnly()))) return false;
        var returned = p.getAnnotation(Patch.Return.class);
        if (returned != null
            && !accepts(p.getType(), Type.getReturnType(descriptor), returned.readOnly()))
          return false;
        if (p.isAnnotationPresent(Patch.This.class)
            && ((access & Opcodes.ACC_STATIC) != 0
                || !accepts(p.getType(), Type.getObjectType(owner), true))) return false;
      }
    }
    return true;
  }

  private static boolean check(Class<?> hook) throws Exception {
    Patch patch = hook.getAnnotation(Patch.class);
    String owner = patch.className().replace('.', '/');
    String method = patch.methodName();
    Set<String> found = new TreeSet<>();
    try (var in = ClassLoader.getSystemResourceAsStream(owner + ".class")) {
      if (in != null)
        new ClassReader(in.readAllBytes())
            .accept(
                new ClassVisitor(Opcodes.ASM9) {
                  public MethodVisitor visitMethod(
                      int access,
                      String name,
                      String descriptor,
                      String signature,
                      String[] errors) {
                    boolean matches =
                        method.startsWith("/")
                            ? name.matches(method.substring(1, method.length() - 1))
                            : name.equals(method);
                    if (matches && compatible(hook, owner, access, descriptor)) found.add(name);
                    return null;
                  }
                },
                ClassReader.SKIP_CODE);
    }
    if (!found.isEmpty() && (!method.equals("/(clear|LoadSoftwareVBO)/") || found.size() == 2))
      return true;
    System.err.println("Incompatible advice " + hook.getName() + " for " + owner + "." + method);
    return false;
  }

  public static void main(String[] args) throws Exception {
    int total = 0, absent = 0;
    for (String group :
        List.of(
            "bootstrap",
            "itembootstrap",
            "actorbootstrap",
            "retainedbootstrap",
            "fullframealpha")) {
      for (Class<?> hook : PatchDiscovery.verify("pzvk.vulkan." + group)) {
        total++;
        if (!check(hook)) absent++;
      }
    }
    System.out.println("Hook inventory " + total + ", incompatible " + absent);
    if (absent != 0 || total != 322) throw new AssertionError("Hook inventory mismatch");
  }
}
