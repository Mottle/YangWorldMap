package moe.liar.yangworldmap.client.identity;

import net.minecraft.world.level.storage.LevelData;

public interface SpawnAccess {
    LevelData.RespawnData yangworldmap$spawn();
    int yangworldmap$generation();
}
