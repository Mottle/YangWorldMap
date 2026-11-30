package moe.liar.yangworldmap.client.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import java.util.function.Supplier;
import net.minecraft.client.renderer.texture.DynamicTexture;

/** DynamicTexture supporting fast per-frame Nearest/Linear filter switching for sharp zoom-in and smooth zoom-out. */
public final class FilterableDynamicTexture extends DynamicTexture {
    private boolean linear;

    public FilterableDynamicTexture(Supplier<String> label, NativeImage pixels) {
        super(label, pixels);
        this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
    }

    public void setLinearFilter(boolean linear) {
        if (this.linear == linear && this.sampler != null) return;
        this.linear = linear;
        this.sampler = RenderSystem.getSamplerCache().getClampToEdge(linear ? FilterMode.LINEAR : FilterMode.NEAREST);
    }
}
