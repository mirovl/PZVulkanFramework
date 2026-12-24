// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.*;
import java.util.*;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.ShaderProgram;
import zombie.core.opengl.ShaderPrograms;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.interfaces.ITexture;
import zombie.iso.IsoPuddles;
import zombie.iso.IsoWater;
import zombie.iso.sprite.SkyBox;

/**
 * Guarded water/shore CPU transport into the common world destination. The original
 * ModelManager/renderSome GL shell still prepares uniforms, VBOs and poststate. Only its complete
 * actual draw is suppressed after admission. No source pixels or mapped GL buffer contents are read
 * by this adapter.
 */
public final class OwnedWaterScene {
  static final int NATIVE_BATCH_SQUARES = 512,
      MAX_SQUARES = 16384,
      MAX_BYTES = 16 * 1024 * 1024,
      MAX_DEPTH = 4;
  static final List<String> SAMPLERS =
      List.of("WaterGroundTex", "WaterTextureReflectionA", "WaterTextureReflectionB");

  private record ModelScope(int program, int player, int first, int count, boolean shore) {}

  private static final class Scope {
    final IsoWater water;
    final ModelScope model;
    final int first, count, batch;
    final boolean shore;
    List<ByteBuffer> chunks = List.of();
    TextureID[] sources;
    NativeModelTexture[] shapes;
    ActorSceneImage[] images;
    long[] versions;
    NativeModelProgram program;
    SceneFrame.Material material;
    WorldSceneState state;
    int next, draws;
    boolean viable, owned;
    String rejection;

    Scope(IsoWater water, ModelScope model, int first, int count, boolean shore, int batch) {
      this.water = water;
      this.model = model;
      this.first = first;
      this.count = count;
      this.shore = shore;
      this.batch = batch;
    }

    long bytes() {
      return chunks.stream().mapToLong(ByteBuffer::remaining).sum();
    }
  }

  private static final ThreadLocal<ArrayDeque<ModelScope>> models =
      ThreadLocal.withInitial(ArrayDeque::new);
  private static final ThreadLocal<ArrayDeque<Scope>> scopes =
      ThreadLocal.withInitial(ArrayDeque::new);
  private static final Map<String, Long> reasons = new LinkedHashMap<>();
  private static long geometries,
      snapshots,
      snapshotBytes,
      accepted,
      acceptedSquares,
      nativeDraws,
      rejected;
  private static boolean failed;

  private OwnedWaterScene() {}

  public static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.worldWater")
        && OwnedVboScene.enabled()
        && !Boolean.getBoolean("pz.vulkan.effectsOff")
        && !failed;
  }

  private static boolean routed() {
    return enabled();
  }

  public static void beginModel(int program, int player, int first, int count, boolean shore) {
    if (!routed()) return;
    models.get().push(new ModelScope(program, player, first, count, shore));
  }

  public static void endModel() {
    var stack = models.get();
    if (!stack.isEmpty()) stack.pop();
    if (stack.isEmpty()) models.remove();
  }

  /** Snapshot every native segment before renderSome maps/uploads any geometry. */
  public static void begin(IsoWater water, int first, int count, boolean shore) {
    if (!routed()) return;
    var stack = scopes.get();
    var model = models.get().peek();
    Scope scope = new Scope(water, model, first, count, shore, NATIVE_BATCH_SQUARES);
    stack.push(scope);

    geometries++;
    try {
      if (stack.size() > MAX_DEPTH)
        throw new IllegalArgumentException("Water scope nesting budget");
      if (water == null
          || model == null
          || model.first != first
          || model.count != count
          || model.shore != shore)
        throw new IllegalArgumentException("Water ModelManager scope mismatch");
      if (model.player < 0 || model.player >= 4 || model.program <= 0)
        throw new IllegalArgumentException("Water player/program contract");
      if (SpriteRenderer.instance.getRenderingPlayerIndex() != model.player)
        throw new IllegalArgumentException("Water rendering player changed");
      int state = SpriteRenderer.instance.getRenderStateIndex();
      Object[][] states =
          (Object[][]) ItemCpuAssets.field(water, shore ? "renderDataShore" : "renderData");
      if (state < 0
          || state >= states.length
          || states[state] == null
          || model.player >= states[state].length)
        throw new IllegalArgumentException("Water render state contract");
      Object data = states[state][model.player];
      if (data == null) throw new IllegalArgumentException("Water CPU render data missing");
      int squares = (int) ItemCpuAssets.field(data, "numSquares");
      if (first < 0 || count < 0 || (long) first + count > squares)
        throw new IllegalArgumentException("Water CPU square range");
      if (IsoPuddles.VBOs.bufferSizeVertices != NATIVE_BATCH_SQUARES * 4)
        throw new IllegalArgumentException("Water native batch size changed");
      long bytes = (long) count * 6 * 64;
      if (bytes + stack.stream().filter(x -> x != scope).mapToLong(Scope::bytes).sum() > MAX_BYTES)
        throw new IllegalArgumentException("Water active snapshot byte budget");
      scope.chunks =
          snapshot((float[]) ItemCpuAssets.field(data, "data"), first, count, NATIVE_BATCH_SQUARES);
      scope.sources = owners(water);
      scope.viable = true;
      snapshots++;
      snapshotBytes += bytes;
    } catch (IllegalArgumentException | UnsupportedOperationException error) {
      reject(scope, error.getMessage());
    }
  }

  public static void end(IsoWater water) {
    var stack = scopes.get();
    if (stack.isEmpty()) {
      scopes.remove();
      return;
    }
    Scope scope = stack.peek();
    if (scope.water != water) throw new IllegalStateException("Water geometry scope order changed");
    stack.pop();
    if (stack.isEmpty()) scopes.remove();
    if (scope.owned && scope.next != scope.chunks.size())
      fail("Water native draw sequence ended early", null);
  }

  /** Generic native-range boundaries may defer here; draw(false) always flushes. */
  public static boolean active() {
    Scope scope = scopes.get().peek();
    return enabled()
        && !OwnedWorldSession.busy
        && scope != null
        && scope.viable
        && !scope.chunks.isEmpty();
  }

  /**
   * Called only at the real GL12 draw boundary, after native effective state. All CPU chunks are
   * already immutable. Before the first takeover, preflight the complete shader/source/raster
   * contract. No later fallback is permitted.
   */
  public static boolean draw(int mode, int start, int end, int count, int type, long offset) {
    Scope scope = scopes.get().peek();
    if (!enabled() || OwnedWorldSession.busy || scope == null) return false;
    if (!scope.viable) {
      nativeDraws++;
      ActorBatchSession.boundary("water native");
      return false;
    }
    try {
      if (scope.next >= scope.chunks.size())
        throw new IllegalArgumentException("Water extra native draw");
      int squares = Math.min(scope.batch, scope.count - scope.next * scope.batch);
      if (mode != GL_TRIANGLES
          || start != 0
          || end != squares * 4
          || count != squares * 6
          || type != GL_UNSIGNED_SHORT
          || offset != 0) throw new IllegalArgumentException("Water native draw shape");
      int id = glGetInteger(GL_CURRENT_PROGRAM);
      if (id != scope.model.program)
        throw new IllegalArgumentException("Water native program changed");
      ShaderProgram shader = ShaderPrograms.getInstance().getProgramByID(id);
      if (shader == null || !Set.of("water", "water_hq").contains(shader.getName()))
        throw new IllegalArgumentException("Water shader family");
      requireEffectiveState();
      WorldSceneState state = new WorldSceneState();
      if (scope.program == null) prepare(scope, shader, state);
      else validate(scope, shader, state);
      ByteBuffer mesh = scope.chunks.get(scope.next).duplicate().order(ByteOrder.nativeOrder());
      try (var frame = new SceneFrame(state.w, state.h, mesh)) {
        var material = new SceneFrame.Material();
        System.arraycopy(scope.material.values, 0, material.values, 0, material.values.length);
        material.nativeProgram = scope.program;
        material.nativeTextures = scope.material.nativeTextures.clone();
        for (int i = 0; i < scope.images.length; i++) {
          var image = scope.images[i];
          image.valid();
          frame.textures.put(material.nativeTextures[i], image);
        }
        frame.draws.add(
            new SceneFrame.Draw(
                0,
                mesh.remaining() / 64,
                material.nativeTextures[0],
                state.state,
                material,
                state.cull,
                state.front,
                state.stencil));
        if (!state.submit(frame, "water"))
          throw new IllegalArgumentException("Water common world admission unavailable");
      }
      scope.owned = true;
      scope.draws++;
      scope.next++;
      accepted++;
      acceptedSquares += squares;
      return true;
    } catch (IllegalArgumentException | UnsupportedOperationException error) {
      if (scope.owned) fail("Water contract changed after ownership", error);
      reject(scope, error.getMessage());
      nativeDraws++;
      ActorBatchSession.boundary("water rejected");
      return false;
    } catch (Exception error) {
      fail(
          scope.owned ? "Water failure after ownership" : "Water capture failure before ownership",
          error);
      return false; // fail always throws
    }
  }

  private static void requireEffectiveState() {
    if (!glIsEnabled(GL_DEPTH_TEST)
        || glGetInteger(GL_DEPTH_FUNC) != GL_LESS
        || glGetBoolean(GL_DEPTH_WRITEMASK)
        || glGetInteger(GL_BLEND_SRC_RGB) != GL_SRC_ALPHA
        || glGetInteger(GL_BLEND_SRC_ALPHA) != GL_SRC_ALPHA
        || glGetInteger(GL_BLEND_DST_RGB) != GL_ONE_MINUS_SRC_ALPHA
        || glGetInteger(GL_BLEND_DST_ALPHA) != GL_ONE_MINUS_SRC_ALPHA)
      throw new IllegalArgumentException("Water effective native raster state");
  }

  private static TextureID texture(ITexture source) {
    if (!(source instanceof Texture texture)
        || texture.getTextureId() == null
        || texture.getTextureId().getID() <= 0)
      throw new IllegalArgumentException("Water native source not ready");
    return texture.getTextureId();
  }

  private static TextureID[] owners(IsoWater water) {
    var sky = SkyBox.getInstance();
    return new TextureID[] {
      texture(water.getTextureBottom()),
      texture(sky.getTextureCurrent()),
      texture(sky.getTexturePrev())
    };
  }

  private static void prepare(Scope scope, ShaderProgram shader, WorldSceneState state)
      throws Exception {
    var program = WorldPrograms.water(shader.getShaderID());
    if (!program.samplers.equals(SAMPLERS))
      throw new IllegalArgumentException("Water sampler contract");
    var material = new SceneFrame.Material();
    program.capture(shader.getShaderID(), material, false);
    material.nativeTextures = new Object[3];
    var shapes = new NativeModelTexture[3];
    var images = new ActorSceneImage[3];
    var versions = new long[3];
    for (int i = 0; i < 3; i++) {
      var shape = NativeModelTexture.capture(shader.getShaderID(), SAMPLERS.get(i));
      if (shape == null || shape.id() != scope.sources[i].getID())
        throw new IllegalArgumentException("Water sampler source identity " + SAMPLERS.get(i));
      var image =
          i == 0
              ? WorldSources.image(scope.sources[i], shape)
              : WorldSky.image(scope.sources[i], shape);
      if (image == null) throw new IllegalArgumentException("Water sky reflection not owned");
      image.valid();
      if (image.owner != null && image.owner.d != LiveActorMaterials.gpu)
        throw new IllegalArgumentException("Water source foreign Vulkan device");
      shapes[i] = shape;
      images[i] = image;
      material.nativeTextures[i] = image.key();
      versions[i] = version(image);
    }
    scope.program = program;
    scope.material = material;
    scope.shapes = shapes;
    scope.images = images;
    scope.versions = versions;
    scope.state = state;
  }

  private static long version(ActorSceneImage image) {
    return image.owner instanceof FoundationResources.Target target ? target.contentVersion : 0;
  }

  private static void validate(Scope scope, ShaderProgram shader, WorldSceneState state) {
    if (!scope.state.contract().equals(state.contract())
        || !scope.state.state.equals(state.state)
        || !Objects.equals(scope.state.stencil, state.stencil)
        || scope.state.cull != state.cull
        || scope.state.front != state.front
        || scope.state.sx != state.sx
        || scope.state.sy != state.sy
        || scope.state.sw != state.sw
        || scope.state.sh != state.sh)
      throw new IllegalArgumentException("Water raster contract changed within geometry");
    if (!Arrays.equals(scope.sources, owners(scope.water)))
      throw new IllegalArgumentException("Water source owner changed within geometry");
    var material = new SceneFrame.Material();
    scope.program.capture(shader.getShaderID(), material, false);
    if (!Arrays.equals(material.values, scope.material.values))
      throw new IllegalArgumentException("Water uniforms changed within geometry");
    for (int i = 0; i < 3; i++) {
      var shape = NativeModelTexture.capture(shader.getShaderID(), SAMPLERS.get(i));
      if (!scope.shapes[i].equals(shape) || version(scope.images[i]) != scope.versions[i])
        throw new IllegalArgumentException("Water source revised within geometry");
      scope.images[i].valid();
    }
  }

  /** Pure CPU snapshot shared by focused tests; packed-color NaN bits are data. */
  static List<ByteBuffer> snapshot(float[] data, int first, int count, int batch) {
    if (data == null
        || first < 0
        || count < 0
        || count > MAX_SQUARES
        || batch < 1
        || batch > NATIVE_BATCH_SQUARES
        || ((long) first + count) * 32 > data.length
        || (long) count * 6 * 64 > MAX_BYTES)
      throw new IllegalArgumentException("Water snapshot range/budget");
    var result = new ArrayList<ByteBuffer>();
    for (int done = 0; done < count; ) {
      int squares = Math.min(batch, count - done);
      var out = ByteBuffer.allocate(squares * 6 * 64).order(ByteOrder.nativeOrder());
      for (int i = 0; i < squares; i++) {
        // Stock renderSome deliberately tests the prefix, omitting firstSquare
        // and restarting local i for each512-square upload. Match it exactly.
        float a = data[i * 32], b = data[i * 32 + 16];
        if (!Float.isFinite(a) || !Float.isFinite(b))
          throw new IllegalArgumentException("Water nonfinite diagonal input");
        int[] corners = a == b ? new int[] {0, 1, 2, 0, 2, 3} : new int[] {1, 2, 3, 1, 3, 0};
        for (int corner : corners) {
          int at = (first + done + i) * 32 + corner * 8;
          for (int j = 0; j < 8; j++)
            if (j != 6 && !Float.isFinite(data[at + j]))
              throw new IllegalArgumentException("Water nonfinite vertex");
          out.putFloat(data[at + 4]).putFloat(data[at + 5]).putFloat(0);
          out.putFloat(data[at]).putFloat(data[at + 1]).putFloat(data[at + 2]);
          out.putFloat(data[at + 3]).putFloat(data[at + 7]);
          int rgba = Float.floatToRawIntBits(data[at + 6]);
          for (int j = 0; j < 4; j++) {
            int shift = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN ? j * 8 : (3 - j) * 8;
            out.putFloat(((rgba >>> shift) & 255) / 255f);
          }
          for (int j = 0; j < 4; j++) out.putFloat(0);
        }
      }
      out.flip();
      result.add(out.asReadOnlyBuffer().order(ByteOrder.nativeOrder()));
      done += squares;
    }
    return List.copyOf(result);
  }

  private static void reject(Scope scope, String reason) {
    scope.viable = false;
    scope.rejection = reason;
    rejected++;
    if (reason == null) reason = "Water scope rejected";
    if (reasons.size() < 24 || reasons.containsKey(reason)) reasons.merge(reason, 1L, Long::sum);
  }

  private static void fail(String reason, Throwable cause) {
    failed = true;
    throw new IllegalStateException(reason, cause);
  }

  public static String stats() {
    return "waterGeometries="
        + geometries
        + " waterSnapshots="
        + snapshots
        + " waterSnapshotBytes="
        + snapshotBytes
        + " waterOwned="
        + accepted
        + " waterSquares="
        + acceptedSquares
        + " waterNativeDraws="
        + nativeDraws
        + " waterRejected="
        + rejected
        + " waterFailed="
        + failed
        + " waterReasons="
        + reasons;
  }

  public static void close() {
    scopes.remove();
    models.remove();
  }
}
