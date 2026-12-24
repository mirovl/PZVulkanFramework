// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import zombie.core.textures.TextureID;

/** Bounded original-native PNG restoration. Eligibility is metadata, never readiness. */
final class NonpackedRehydration {
  static long eligibleAttempts, waits, completedUploads, completedBytes;

  private NonpackedRehydration() {}

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.rehydrateNonpackedSources")
        && DirectAssetSources.nonpackedEnabled();
  }

  static boolean eligible(TextureID id, NativeModelTexture shape) {
    return enabled()
        && id != null
        && shape != null
        && !shape.array()
        && shape.layers() == 1
        && shape.levels() == 1
        && DirectAssetSources.restorableNonpacked(
            id,
            new ChunkAssets.Stamp(
                shape.width(),
                shape.height(),
                shape.magLinear(),
                shape.repeat(),
                WorldMipAtlas.revision(id),
                shape.id()));
  }

  static boolean failed(TextureID id, NativeModelTexture shape) {
    return enabled()
        && id != null
        && shape != null
        && !shape.array()
        && shape.layers() == 1
        && shape.levels() == 1
        && DirectAssetSources.failedNonpacked(
            id,
            new ChunkAssets.Stamp(
                shape.width(),
                shape.height(),
                shape.magLinear(),
                shape.repeat(),
                WorldMipAtlas.revision(id),
                shape.id()));
  }

  static String stats() {
    return "nonpackedRehydrateEnabled="
        + enabled()
        + " nonpackedRehydrateEligibleAttempts="
        + eligibleAttempts
        + " nonpackedRehydrateWaits="
        + waits
        + " nonpackedRehydrateCompletedUploads="
        + completedUploads
        + " nonpackedRehydrateCompletedBytes="
        + completedBytes;
  }
}
