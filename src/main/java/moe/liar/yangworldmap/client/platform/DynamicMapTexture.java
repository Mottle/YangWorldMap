package moe.liar.yangworldmap.client.platform;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.Dumpable;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/** Blaze3D dynamic GPU texture adapter isolating NativeImage, AbstractTexture/DynamicTexture, SamplerCache, and CommandEncoder. */
public final class DynamicMapTexture implements AutoCloseable {
    private static final int MAX_MIP_LEVELS = 4;
    // Shared render-thread staging buffers (avoids retaining ~0.3-1.3 MiB DirectByteBuffer per tile).
    private static ByteBuffer sharedUploadScratch;
    private static ByteBuffer sharedMipScratchA;
    private static ByteBuffer sharedMipScratchB;

    private static ByteBuffer ensureUploadScratch(int bytes) {
        if (sharedUploadScratch == null || sharedUploadScratch.capacity() < bytes) {
            sharedUploadScratch = ByteBuffer.allocateDirect(bytes);
        }
        return sharedUploadScratch;
    }

    private static ByteBuffer ensureMipScratch(boolean useA, int bytes) {
        ByteBuffer buf = useA ? sharedMipScratchA : sharedMipScratchB;
        if (buf == null || buf.capacity() < bytes) {
            buf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
            if (useA) sharedMipScratchA = buf;
            else sharedMipScratchB = buf;
        }
        return buf;
    }

    private static int computeMipLevels(int width, int height) {
        int levels = 1;
        int w = width, h = height;
        while (levels < MAX_MIP_LEVELS && (w & 1) == 0 && (h & 1) == 0 && w >= 2 && h >= 2) {
            w >>= 1;
            h >>= 1;
            levels++;
        }
        return levels;
    }

    /** Estimates GPU texture memory including mipmap chain when {@code filterable} is enabled. */
    public static long estimatedGpuBytes(int width, int height, boolean filterable) {
        if (width <= 0 || height <= 0) return 0L;
        if (!filterable) return (long) width * height * 4L;
        int levels = computeMipLevels(width, height);
        long total = 0L;
        int w = width, h = height;
        for (int i = 0; i < levels; i++) {
            total += (long) w * h * 4L;
            w >>= 1;
            h >>= 1;
        }
        return total;
    }

    /**
     * Copies average 4-connected opaque neighbor RGB into transparent pixels (keeping alpha 0)
     * so hardware linear/mipmap sampling does not produce dark fringes along explored map borders.
     */
    public static void dilateTransparentEdgesAbgr(IntBuffer buf, int width, int height, int x0, int y0, int x1, int y1) {
        if (width <= 0 || height <= 0 || x1 < x0 || y1 < y0) return;
        int cx0 = Math.max(0, x0), cy0 = Math.max(0, y0);
        int cx1 = Math.min(width - 1, x1), cy1 = Math.min(height - 1, y1);
        for (int y = cy0; y <= cy1; y++) {
            int row = y * width;
            for (int x = cx0; x <= cx1; x++) {
                int i = row + x;
                int p = buf.get(i);
                if ((p >>> 24) != 0) continue;
                int r = 0, g = 0, b = 0, n = 0;
                if (x > 0) {
                    int nb = buf.get(i - 1);
                    if ((nb >>> 24) != 0) { r += nb & 255; g += (nb >> 8) & 255; b += (nb >> 16) & 255; n++; }
                }
                if (x + 1 < width) {
                    int nb = buf.get(i + 1);
                    if ((nb >>> 24) != 0) { r += nb & 255; g += (nb >> 8) & 255; b += (nb >> 16) & 255; n++; }
                }
                if (y > 0) {
                    int nb = buf.get(i - width);
                    if ((nb >>> 24) != 0) { r += nb & 255; g += (nb >> 8) & 255; b += (nb >> 16) & 255; n++; }
                }
                if (y + 1 < height) {
                    int nb = buf.get(i + width);
                    if ((nb >>> 24) != 0) { r += nb & 255; g += (nb >> 8) & 255; b += (nb >> 16) & 255; n++; }
                }
                int dilated = n > 0 ? (((b / n) << 16) | ((g / n) << 8) | (r / n)) : 0;
                if (dilated != p) buf.put(i, dilated);
            }
        }
    }

    private static ByteBuffer uploadLevel0(CommandEncoder encoder, GpuTexture target, NativeImage pixels,
                                           int x0, int y0, int w, int h) {
        int bpp = pixels.format().components();
        int srcStride = pixels.getWidth() * bpp;
        int dstStride = w * bpp;
        ByteBuffer src = pixels.getPixelBytes();
        ByteBuffer upload;
        if (x0 == 0 && w == pixels.getWidth()) {
            upload = src.slice(y0 * srcStride, h * dstStride);
        } else {
            int bytes = h * dstStride;
            ByteBuffer scratch = ensureUploadScratch(bytes);
            for (int row = 0; row < h; row++) {
                scratch.put(row * dstStride, src, (y0 + row) * srcStride + x0 * bpp, dstStride);
            }
            upload = scratch.slice(0, bytes);
        }
        encoder.writeToTexture(target, upload, 0, 0, x0, y0, w, h);
        return src;
    }

    private static NativeImage extractPixels(AbstractTexture tex) {
        if (tex instanceof DynamicTexture dynamic) return dynamic.getPixels();
        if (tex instanceof MipmappedMapTexture mipmapped) return mipmapped.getPixels();
        return null;
    }

    private static final ByteBuffer[] NO_MIPS = new ByteBuffer[0];

    /** Off-thread prepared RGBA8 image and optional prebuilt mipmap levels for fast Render-thread upload. */
    public static final class PreparedTile {
        final int width;
        final int height;
        final ByteBuffer level0;
        final ByteBuffer[] mipLevels;

        PreparedTile(int width, int height, ByteBuffer level0, ByteBuffer[] mipLevels) {
            this.width = width;
            this.height = height;
            this.level0 = level0;
            this.mipLevels = mipLevels == null ? NO_MIPS : mipLevels;
        }

        public int mipCount() { return mipLevels.length; }
        public int mipBytes(int index) { return mipLevels[index].remaining(); }
    }

    private static ByteBuffer[] buildMipLevels(ByteBuffer level0Src, int width, int height, int mipLevels) {
        if (mipLevels <= 1) return NO_MIPS;
        ByteBuffer[] out = new ByteBuffer[mipLevels - 1];
        int prevW = width, prevH = height, prevStride = width * 4;
        ByteBuffer prevBuf = level0Src.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int level = 1; level < mipLevels; level++) {
            int mw = Math.max(1, prevW >> 1);
            int mh = Math.max(1, prevH >> 1);
            int bytes = mw * mh * 4;
            ByteBuffer dst = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
            downsampleMipLevel(prevBuf, prevStride, 0, 0, dst, mw, mh);
            dilateTransparentEdgesAbgr(dst.asIntBuffer(), mw, mh, 0, 0, mw - 1, mh - 1);
            out[level - 1] = dst;
            prevBuf = dst;
            prevW = mw;
            prevH = mh;
            prevStride = mw * 4;
        }
        return out;
    }

    private static void downsampleMipLevel(ByteBuffer prevBuf, int prevStride, int prevOffX, int prevOffY,
                                           ByteBuffer dst, int mw, int mh) {
        for (int mz = 0; mz < mh; mz++) {
            int sy0 = prevOffY + mz * 2;
            int row0 = sy0 * prevStride;
            int row1 = row0 + prevStride;
            int dstRow = mz * mw * 4;
            for (int mx = 0; mx < mw; mx++) {
                int sx0 = (prevOffX + mx * 2) * 4;
                int p0 = prevBuf.getInt(row0 + sx0);
                int p1 = prevBuf.getInt(row0 + sx0 + 4);
                int p2 = prevBuf.getInt(row1 + sx0);
                int p3 = prevBuf.getInt(row1 + sx0 + 4);
                int a0 = p0 >>> 24, a1 = p1 >>> 24, a2 = p2 >>> 24, a3 = p3 >>> 24;
                int sumA = a0 + a1 + a2 + a3;
                int di = dstRow + mx * 4;
                if (sumA == 0) {
                    dst.putInt(di, 0);
                    continue;
                }
                int r = ((p0 & 255) * a0 + (p1 & 255) * a1 + (p2 & 255) * a2 + (p3 & 255) * a3 + (sumA >> 1)) / sumA;
                int g = (((p0 >> 8) & 255) * a0 + ((p1 >> 8) & 255) * a1 + ((p2 >> 8) & 255) * a2 + ((p3 >> 8) & 255) * a3 + (sumA >> 1)) / sumA;
                int b = (((p0 >> 16) & 255) * a0 + ((p1 >> 16) & 255) * a1 + ((p2 >> 16) & 255) * a2 + ((p3 >> 16) & 255) * a3 + (sumA >> 1)) / sumA;
                int a = Math.max(1, (sumA + 2) >> 2);
                dst.putInt(di, (a << 24) | (b << 16) | (g << 8) | r);
            }
        }
    }

    /** Pure-CPU, worker-thread-safe preparation: ABGR conversion, edge dilation, and mipmap generation. */
    public static PreparedTile prepareFromPixels(int width, int height, int[] argb, boolean filterable, boolean forceOpaqueNonZero) {
        int total = width * height;
        ByteBuffer level0 = ByteBuffer.allocate(total * 4).order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer dst = level0.asIntBuffer();
        if (forceOpaqueNonZero) {
            for (int i = 0; i < total; i++) {
                int p = argb[i];
                dst.put(i, argbToAbgr((p >>> 24) != 0 ? (p | 0xff000000) : p));
            }
        } else {
            for (int i = 0; i < total; i++) dst.put(i, argbToAbgr(argb[i]));
        }
        ByteBuffer[] mips = NO_MIPS;
        if (filterable) {
            dilateTransparentEdgesAbgr(dst, width, height, 0, 0, width - 1, height - 1);
            mips = buildMipLevels(level0, width, height, computeMipLevels(width, height));
        }
        return new PreparedTile(width, height, level0, mips);
    }

    private static final class MipmappedMapTexture extends AbstractTexture implements Dumpable {
        private final NativeImage pixels;
        private final int mipLevels;
        private boolean linear;
        private boolean mipmap;

        MipmappedMapTexture(Supplier<String> label, NativeImage pixels) {
            this(label, pixels, null);
        }

        MipmappedMapTexture(Supplier<String> label, NativeImage pixels, ByteBuffer[] prebuiltMips) {
            this.pixels = pixels;
            this.mipLevels = computeMipLevels(pixels.getWidth(), pixels.getHeight());
            GpuDevice device = RenderSystem.getDevice();
            this.texture = device.createTexture(label, 5, GpuFormat.RGBA8_UNORM,
                    pixels.getWidth(), pixels.getHeight(), 1, mipLevels);
            this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST, false);
            this.textureView = device.createTextureView(this.texture);
            if (prebuiltMips != null && prebuiltMips.length == mipLevels - 1) {
                CommandEncoder encoder = device.createCommandEncoder();
                int w = pixels.getWidth(), h = pixels.getHeight();
                uploadLevel0(encoder, texture, pixels, 0, 0, w, h);
                for (int level = 1; level < mipLevels; level++) {
                    w = Math.max(1, w >> 1);
                    h = Math.max(1, h >> 1);
                    ByteBuffer mip = prebuiltMips[level - 1];
                    int bytes = mip.capacity();
                    ByteBuffer dst = ensureMipScratch(true, bytes);
                    dst.put(0, mip, 0, bytes);
                    encoder.writeToTexture(texture, dst.slice(0, bytes), level, 0, 0, 0, w, h);
                }
            } else {
                uploadSubRect(0, 0, pixels.getWidth(), pixels.getHeight());
            }
        }

        NativeImage getPixels() { return pixels; }

        void setFilter(boolean linear, boolean mipmap) {
            if (this.linear == linear && this.mipmap == mipmap && this.sampler != null) return;
            this.linear = linear;
            this.mipmap = mipmap;
            this.sampler = RenderSystem.getSamplerCache().getClampToEdge(linear ? FilterMode.LINEAR : FilterMode.NEAREST, linear && mipmap);
        }

        void uploadSubRect(int x, int y, int width, int height) {
            if (pixels == null || pixels.isClosed() || texture == null || width <= 0 || height <= 0) return;
            int baseW = pixels.getWidth(), baseH = pixels.getHeight();
            int x0 = Math.max(0, x), y0 = Math.max(0, y);
            int x1 = Math.min(baseW, x + width), y1 = Math.min(baseH, y + height);
            int w = x1 - x0, h = y1 - y0;
            if (w <= 0 || h <= 0) return;
            int bpp = pixels.format().components();
            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            ByteBuffer src = uploadLevel0(encoder, texture, pixels, x0, y0, w, h);

            if (mipLevels <= 1 || bpp != 4) return;
            int srcStride = baseW * bpp;
            int align = 1 << (mipLevels - 1);
            int ax0 = (x0 / align) * align;
            int ay0 = (y0 / align) * align;
            int ax1 = Math.min(baseW, ((x1 + align - 1) / align) * align);
            int ay1 = Math.min(baseH, ((y1 + align - 1) / align) * align);
            int prevW = ax1 - ax0;
            int prevH = ay1 - ay0;
            int prevStride = srcStride;
            int prevOffX = ax0;
            int prevOffY = ay0;
            ByteBuffer prevBuf = src.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            boolean useA = true;
            for (int level = 1; level < mipLevels; level++) {
                int mw = Math.max(1, prevW >> 1);
                int mh = Math.max(1, prevH >> 1);
                int bytes = mw * mh * 4;
                ByteBuffer dst = ensureMipScratch(useA, bytes);
                useA = !useA;
                downsampleMipLevel(prevBuf, prevStride, prevOffX, prevOffY, dst, mw, mh);
                int dstX = ax0 >> level;
                int dstY = ay0 >> level;
                dilateTransparentEdgesAbgr(dst.asIntBuffer(), mw, mh, 0, 0, mw - 1, mh - 1);
                encoder.writeToTexture(texture, dst.slice(0, bytes), level, 0, dstX, dstY, mw, mh);
                prevBuf = dst;
                prevW = mw;
                prevH = mh;
                prevStride = mw * 4;
                prevOffX = 0;
                prevOffY = 0;
            }
        }

        @Override
        public void close() {
            pixels.close();
            super.close();
        }

        @Override
        public void dumpContents(Identifier selfId, Path dir) throws IOException {
            if (!pixels.isClosed()) {
                pixels.writeToFile(dir.resolve(selfId.toDebugFileName() + ".png"));
            }
        }
    }

    private final Identifier id;
    private final AbstractTexture texture;

    private DynamicMapTexture(Identifier id, AbstractTexture texture) {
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
        return wrapPrepared(id, prepareFromPixels(width, height, argb, filterable, false), filterable);
    }

    public static DynamicMapTexture wrapPrepared(Identifier id, PreparedTile prepared, boolean filterable) {
        NativeImage image = null;
        AbstractTexture tex = null;
        try {
            image = new NativeImage(prepared.width, prepared.height, false);
            image.getPixelBytes().put(0, prepared.level0, 0, prepared.level0.capacity());
            tex = filterable
                    ? new MipmappedMapTexture(() -> id.toString(), image, prepared.mipLevels)
                    : new DynamicTexture(() -> id.toString(), image);
            Minecraft.getInstance().getTextureManager().register(id, tex);
            return new DynamicMapTexture(id, tex);
        } catch (Throwable t) {
            if (tex != null) tex.close();
            else if (image != null) image.close();
            throw t;
        }
    }

    public static DynamicMapTexture wrap(Identifier id, NativeImage image, boolean filterable) {
        AbstractTexture tex = null;
        try {
            tex = filterable
                    ? new MipmappedMapTexture(() -> id.toString(), image)
                    : new DynamicTexture(() -> id.toString(), image);
            Minecraft.getInstance().getTextureManager().register(id, tex);
            return new DynamicMapTexture(id, tex);
        } catch (Throwable t) {
            if (tex != null) tex.close();
            else image.close();
            throw t;
        }
    }

    public static void setFilter(Identifier id, boolean linear, boolean mipmap) {
        var mc = Minecraft.getInstance();
        if (mc != null && mc.getTextureManager().getTexture(id) instanceof MipmappedMapTexture mipmapped) {
            mipmapped.setFilter(linear, mipmap);
        }
    }

    public static void setLinearFilter(Identifier id, boolean linear) {
        setFilter(id, linear, linear);
    }

    public static NativeImage pixelsOf(Identifier id) {
        var mc = Minecraft.getInstance();
        return mc == null ? null : extractPixels(mc.getTextureManager().getTexture(id));
    }

    public static void release(Identifier id) {
        if (id == null) return;
        var mc = Minecraft.getInstance();
        if (mc != null && mc.getTextureManager() != null) mc.getTextureManager().release(id);
    }

    public Identifier id() { return id; }

    public NativeImage pixels() {
        return extractPixels(texture);
    }

    public void uploadSubRect(int x, int y, int width, int height) {
        if (texture instanceof MipmappedMapTexture mipmapped) {
            mipmapped.uploadSubRect(x, y, width, height);
            return;
        }
        NativeImage pixels = pixels();
        if (pixels == null || width <= 0 || height <= 0) return;
        uploadLevel0(RenderSystem.getDevice().createCommandEncoder(), texture.getTexture(), pixels, x, y, width, height);
    }

    /** Updates changed pixels in place and uploads the dirty bounding box; returns null when unchanged. */
    public int[] updatePixelsDiff(int[] argb, int width, int height) {
        NativeImage image = pixels();
        if (image == null) return null;
        boolean mipmapped = texture instanceof MipmappedMapTexture;
        IntBuffer dst = image.getPixelBytes().order(ByteOrder.nativeOrder()).asIntBuffer();
        int minX = width, minZ = height, maxX = -1, maxZ = -1;
        for (int z = 0; z < height; z++) {
            int row = z * width;
            for (int x = 0; x < width; x++) {
                int i = row + x;
                int abgr = argbToAbgr(argb[i]);
                int prev = dst.get(i);
                if (prev == abgr) continue;
                if (mipmapped && (abgr >>> 24) == 0 && (prev >>> 24) == 0) continue;
                dst.put(i, abgr);
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (z < minZ) minZ = z;
                if (z > maxZ) maxZ = z;
            }
        }
        if (maxX < minX) return null;
        if (mipmapped) {
            minX = Math.max(0, minX - 1);
            minZ = Math.max(0, minZ - 1);
            maxX = Math.min(width - 1, maxX + 1);
            maxZ = Math.min(height - 1, maxZ + 1);
            dilateTransparentEdgesAbgr(dst, width, height, minX, minZ, maxX, maxZ);
        }
        uploadSubRect(minX, minZ, maxX - minX + 1, maxZ - minZ + 1);
        return new int[]{minX, minZ, maxX, maxZ};
    }

    @Override
    public void close() {
        release(id);
    }
}
