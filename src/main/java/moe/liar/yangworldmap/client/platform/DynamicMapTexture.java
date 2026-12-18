package moe.liar.yangworldmap.client.platform;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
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

    private static int argbToAbgr(int argb) {
        return (argb & 0xff00ff00) | ((argb & 0xff) << 16) | ((argb >>> 16) & 0xff);
    }

    public static DynamicMapTexture createFromPixels(Identifier id, int width, int height, int[] argb, boolean filterable) {
        NativeImage image = new NativeImage(width, height, false);
        try {
            IntBuffer dst = image.getPixelBytes().order(ByteOrder.nativeOrder()).asIntBuffer();
            int total = width * height;
            for (int i = 0; i < total; i++) dst.put(i, argbToAbgr(argb[i]));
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
        IntBuffer dst = image.getPixelBytes().order(ByteOrder.nativeOrder()).asIntBuffer();
        int minX = width, minZ = height, maxX = -1, maxZ = -1;
        for (int z = 0; z < height; z++) {
            int row = z * width;
            for (int x = 0; x < width; x++) {
                int i = row + x;
                int abgr = argbToAbgr(argb[i]);
                if (dst.get(i) == abgr) continue;
                dst.put(i, abgr);
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (z < minZ) minZ = z;
                if (z > maxZ) maxZ = z;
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
