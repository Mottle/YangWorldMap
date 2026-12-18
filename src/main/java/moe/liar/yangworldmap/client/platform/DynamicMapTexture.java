package moe.liar.yangworldmap.client.platform;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import java.nio.ByteBuffer;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/** Blaze3D dynamic GPU texture adapter isolating NativeImage, DynamicTexture, SamplerCache, and CommandEncoder. */
public final class DynamicMapTexture implements AutoCloseable {
    private static final class FilterableTexture extends DynamicTexture {
        private boolean linear;

        FilterableTexture(Supplier<String> label, NativeImage pixels) {
            super(label, pixels);
            this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        }

        void setLinearFilter(boolean linear) {
            if (this.linear == linear && this.sampler != null) return;
            this.linear = linear;
            this.sampler = RenderSystem.getSamplerCache().getClampToEdge(linear ? FilterMode.LINEAR : FilterMode.NEAREST);
        }
    }

    private final Identifier id;
    private final DynamicTexture texture;
    private ByteBuffer uploadScratch;

    private DynamicMapTexture(Identifier id, DynamicTexture texture) {
        this.id = id;
        this.texture = texture;
    }

    public static DynamicMapTexture create(Identifier id, int width, int height, boolean zeroFill, boolean filterable) {
        return wrap(id, new NativeImage(width, height, zeroFill), filterable);
    }

    public static DynamicMapTexture createFromPixels(Identifier id, int width, int height, int[] argb, boolean filterable) {
        NativeImage image = new NativeImage(width, height, false);
        try {
            for (int z = 0; z < height; z++) {
                for (int x = 0; x < width; x++) image.setPixel(x, z, argb[z * width + x]);
            }
        } catch (Throwable t) {
            image.close();
            throw t;
        }
        return wrap(id, image, filterable);
    }

    public static DynamicMapTexture wrap(Identifier id, NativeImage image, boolean filterable) {
        DynamicTexture tex = null;
        try {
            tex = filterable
                    ? new FilterableTexture(() -> id.toString(), image)
                    : new DynamicTexture(() -> id.toString(), image);
            Minecraft.getInstance().getTextureManager().register(id, tex);
            return new DynamicMapTexture(id, tex);
        } catch (Throwable t) {
            if (tex != null) tex.close();
            else image.close();
            throw t;
        }
    }

    public static void setLinearFilter(Identifier id, boolean linear) {
        var mc = Minecraft.getInstance();
        if (mc != null && mc.getTextureManager().getTexture(id) instanceof FilterableTexture filterable) {
            filterable.setLinearFilter(linear);
        }
    }

    public static NativeImage pixelsOf(Identifier id) {
        var mc = Minecraft.getInstance();
        if (mc != null && mc.getTextureManager().getTexture(id) instanceof DynamicTexture dynamic) {
            return dynamic.getPixels();
        }
        return null;
    }

    public static void release(Identifier id) {
        if (id == null) return;
        var mc = Minecraft.getInstance();
        if (mc != null && mc.getTextureManager() != null) mc.getTextureManager().release(id);
    }

    public Identifier id() { return id; }

    public NativeImage pixels() { return texture.getPixels(); }

    public void uploadSubRect(int x, int y, int width, int height) {
        NativeImage pixels = texture.getPixels();
        if (pixels == null || width <= 0 || height <= 0) return;
        int bpp = pixels.format().components();
        int srcStride = pixels.getWidth() * bpp;
        int dstStride = width * bpp;
        ByteBuffer src = pixels.getPixelBytes();
        ByteBuffer upload;
        if (x == 0 && width == pixels.getWidth()) {
            upload = src.slice(y * srcStride, height * dstStride);
        } else {
            int bytes = height * dstStride;
            if (uploadScratch == null || uploadScratch.capacity() < bytes) {
                uploadScratch = ByteBuffer.allocateDirect(bytes);
            }
            for (int row = 0; row < height; row++) {
                uploadScratch.put(row * dstStride, src, (y + row) * srcStride + x * bpp, dstStride);
            }
            upload = uploadScratch.slice(0, bytes);
        }
        RenderSystem.getDevice().createCommandEncoder()
                .writeToTexture(texture.getTexture(), upload, 0, 0, x, y, width, height);
    }

    /** Updates changed pixels in place and uploads the dirty bounding box; returns null when unchanged. */
    public int[] updatePixelsDiff(int[] argb, int width, int height) {
        NativeImage image = texture.getPixels();
        if (image == null) return null;
        int minX = width, minZ = height, maxX = -1, maxZ = -1;
        for (int z = 0; z < height; z++) {
            for (int x = 0; x < width; x++) {
                int value = argb[z * width + x];
                if (image.getPixel(x, z) == value) continue;
                image.setPixel(x, z, value);
                minX = Math.min(minX, x);
                minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x);
                maxZ = Math.max(maxZ, z);
            }
        }
        if (maxX < minX) return null;
        uploadSubRect(minX, minZ, maxX - minX + 1, maxZ - minZ + 1);
        return new int[]{minX, minZ, maxX, maxZ};
    }

    @Override
    public void close() {
        uploadScratch = null;
        release(id);
    }
}
