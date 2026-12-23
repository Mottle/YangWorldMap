package moe.liar.yangworldmap.client.render;

final class GuiQuadBatchVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static void verifyOverlayBatch() throws ReflectiveOperationException {
        // Verify GuiQuadBatch groups multiple textured quads with the same texture and differing tints into 1 group.
        var texId = net.minecraft.resources.Identifier.fromNamespaceAndPath("yangworldmap", "test/batch_icon");
        GuiQuadBatch texBatch = new GuiQuadBatch();
        texBatch.texturedQuad(texId, 10f, 10f, 18f, 18f, 0f, 0f, 1f, 1f, 0xffffffff);
        texBatch.texturedQuad(texId, 24f, 12f, 32f, 20f, 0f, 0f, 1f, 1f, 0x80ff5555);
        check(texBatch.texturedGroupCount() == 1 && texBatch.texturedQuadCount() == 2,
                "GuiQuadBatch merges multiple quads sharing one texture into a single group");
        texBatch.rect(1, 2, 3, 4, 0xffffffff);
        texBatch.defer(() -> { throw new AssertionError("stale overlay text"); });
        texBatch.reset();
        check(texBatch.isEmpty() && texBatch.texturedQuadCount() == 0, "No geometry survives an interrupted HUD draw");
        texBatch.flushAll(null);
        var otherIcon = texId.withSuffix("_other");
        for (var order : java.util.List.of(java.util.List.of(texId, otherIcon), java.util.List.of(otherIcon, texId))) {
            texBatch.reset();
            for (var id : order) texBatch.texturedQuad(id, 1, 1, 9, 9, 0, 0, 1, 1, 0xffffffff);
            texBatch.texturedQuad(order.getFirst(), 2, 2, 10, 10, 0, 0, 1, 1, 0xffffffff);
            check(texBatch.texturedOrder().equals(order),
                    "Texture grouping follows the first appearance of each icon in the current draw");
        }

        // Verify DynamicMapTexture.prepareFromPixels computes 3 mip levels (8x8, 4x4, 2x2) headless on CPU.
        int[] srcPixels = new int[16 * 16];
        java.util.Arrays.fill(srcPixels, 0xff22aa44);
        var prepared = moe.liar.yangworldmap.client.platform.DynamicMapTexture.prepareFromPixels(16, 16, srcPixels, true, false);
        check(prepared.mipCount() == 3, "prepareFromPixels builds 3 mip levels for 16x16 (got " + prepared.mipCount() + ")");
        check(prepared.mipBytes(0) == 256 && prepared.mipBytes(1) == 64 && prepared.mipBytes(2) == 16,
                "prepareFromPixels mip byte sizes match 8x8, 4x4, 2x2 RGBA");
    }
}
