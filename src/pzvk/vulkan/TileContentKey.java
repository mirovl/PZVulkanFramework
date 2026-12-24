// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.io.*;
import java.security.*;
import java.util.*;

/**
 * Exact input identity: digest of all GPU-consumed values plus actual texture object identities.
 */
final class TileContentKey {
  private final byte[] digest;
  private final Object[] textures;

  TileContentKey(TileFrame f) {
    try {
      var md = MessageDigest.getInstance("SHA-256");
      md.update(f.vertices.duplicate());
      textures = f.textures.keySet().toArray();
      var ids = new IdentityHashMap<Object, Integer>();
      for (int i = 0; i < textures.length; i++) ids.put(textures[i], i);
      var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), md));
      out.writeInt(f.width);
      out.writeInt(f.height);
      out.writeInt(textures.length);
      for (var source : f.textures.values()) {
        out.writeInt(source.width());
        out.writeInt(source.height());
        out.writeBoolean(source.linear());
        out.writeBoolean(source.repeat());
        out.writeLong(source.revision());
      }
      out.writeInt(f.draws.size());
      for (var d : f.draws) {
        out.writeInt(d.first());
        out.writeInt(d.count());
        out.writeInt(d.texture() == null ? -1 : ids.get(d.texture()));
        out.writeInt(d.depth() == null ? -1 : ids.get(d.depth()));
        out.writeInt(d.mask() == null ? -1 : ids.get(d.mask()));
        var s = d.state();
        out.writeBoolean(s.blend());
        out.writeInt(s.src());
        out.writeInt(s.dst());
        out.writeInt(s.srcA());
        out.writeInt(s.dstA());
        out.writeInt(s.equation());
        out.writeInt(s.colorMask());
        out.writeBoolean(s.depthTest());
        out.writeBoolean(s.depthWrite());
        out.writeInt(s.depthFunc());
        out.writeBoolean(s.alphaTest());
        out.writeInt(d.shader());
        out.writeFloat(d.z());
        out.writeFloat(d.from());
        out.writeFloat(d.to());
        for (float v : d.matrix()) out.writeFloat(v);
      }
      out.flush();
      digest = md.digest();
    } catch (IOException | NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(digest);
  }

  @Override
  public boolean equals(Object other) {
    if (!(other instanceof TileContentKey k)
        || !Arrays.equals(digest, k.digest)
        || textures.length != k.textures.length) return false;
    for (int i = 0; i < textures.length; i++) if (textures[i] != k.textures[i]) return false;
    return true;
  }
}
