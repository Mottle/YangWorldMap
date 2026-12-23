package moe.liar.yangworldmap.client;

import moe.liar.yangworldmap.core.WorldProfile;
import moe.liar.yangworldmap.storage.WorldDataStore;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Client-thread barrier for operations that archive the on-disk state of one or more profiles. */
public final class ProfileArchives {
    private final WorldDataStore data;
    private final JourneyPersistence journeys;
    private final BooleanSupplier activeReadOnly;
    private final Supplier<TerrainEngine.SaveResult> flushTerrain;

    ProfileArchives(WorldDataStore data, JourneyPersistence journeys, BooleanSupplier activeReadOnly,
                    Supplier<TerrainEngine.SaveResult> flushTerrain) {
        this.data = data;
        this.journeys = journeys;
        this.activeReadOnly = activeReadOnly;
        this.flushTerrain = flushTerrain;
    }

    void savePersonalData(WorldProfile profile) throws IOException {
        for (var member : profile.instances) {
            if (!journeys.persistInstance(member.id, activeReadOnly.getAsBoolean())) {
                throw new IOException(Component.translatable("yangworldmap.ui.save_failed_retry").getString());
            }
        }
    }

    private void prepare(Collection<WorldProfile> profiles) throws IOException {
        for (WorldProfile profile : profiles) savePersonalData(profile);
        var result = flushTerrain.get();
        if (!result.success()) throw new IOException(result.error());
    }

    public void export(WorldProfile profile, Path destination) throws IOException {
        prepare(List.of(profile));
        data.exportProfile(profile, destination);
    }

    public void merge(WorldProfile target, WorldProfile source, Path backup) throws IOException {
        prepare(List.of(target, source));
        data.merge(target, source, backup);
    }

    @FunctionalInterface
    public interface BackupPath { Path forProfile(String id) throws IOException; }

    public void backupBinding(WorldProfile selected, String binding, BackupPath path) throws IOException {
        var affected = data.profiles().stream().filter(p -> p == selected || p.bindings.contains(binding)).toList();
        prepare(affected);
        for (var profile : affected) data.exportProfile(profile, path.forProfile(profile.id));
    }
}
