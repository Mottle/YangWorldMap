package dev.yang.worldmap;

import com.mojang.logging.LogUtils;
import net.neoforged.fml.common.Mod;
import org.slf4j.Logger;

@Mod(YangWorldMap.MOD_ID)
public final class YangWorldMap {
    public static final String MOD_ID = "yangworldmap";
    public static final Logger LOGGER = LogUtils.getLogger();

    public YangWorldMap() {
        LOGGER.info("YangWorldMap initialized");
    }
}
