package moe.liar.yangworldmap.client.ui;

import com.google.gson.JsonParser;
import dev.fallacy.lib.ui.binding.BindingContext;
import dev.fallacy.lib.ui.binding.BindingSchema;
import dev.fallacy.lib.ui.binding.MutableValue;
import dev.fallacy.lib.ui.event.RegisterUiEvent;
import moe.liar.yangworldmap.YangWorldMap;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.platform.UiWindows;
import moe.liar.yangworldmap.core.MapInstance;
import moe.liar.yangworldmap.core.WorldProfile;
import moe.liar.yangworldmap.terrain.TerrainLayout;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipFile;

final class ProfilesUi {
    private static final String ID = "yangworldmap:profiles";
    private static final ExecutorService USAGE_EXECUTOR = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, "yangworldmap-usage");
                t.setDaemon(true);
                return t;
            });

    record Usage(long terrainBytes, long waypointBytes, long backupBytes) {}

    private static final BindingSchema SCHEMA = BindingSchema.builder()
            .value("profiles", List.class, false)
            .value("instances", List.class, false)
            .value("sources", List.class, false)
            .value("profile", String.class, true)
            .value("instance", String.class, true)
            .value("source", String.class, true)
            .value("profileName", String.class, true)
            .value("instanceName", String.class, true)
            .value("archive", String.class, true)
            .value("usage", String.class, false)
            .value("status", String.class, false)
            .value("backfill", String.class, false)
            .value("progress", Double.class, false)
            .value("headline", String.class, false)
            .value("modeLabel", String.class, false)
            .value("managing", Boolean.class, false)
            .value("browsing", Boolean.class, false)
            .action("rename")
            .action("toggleMode")
            .action("choose")
            .action("create")
            .action("skip")
            .action("renameProfile")
            .action("renameInstance")
            .action("bind")
            .action("previewMerge")
            .action("merge")
            .action("import")
            .action("export")
            .action("backfill")
            .action("cancelBackfill")
            .action("clearCache")
            .action("deleteProfile")
            .action("refreshUsage")
            .build();

    private ProfilesUi() {}

    private static Component t(String key) {
        return Component.translatable("yangworldmap.ui." + key);
    }

    private static String text(String key, String fallback) {
        return Component.translatableWithFallback("yangworldmap.ui." + key, fallback).getString();
    }

    static void register(RegisterUiEvent event) {
        event.registerDefinition(BundledLayouts.load("profiles"), SCHEMA);
        event.registerPreview(ID, () -> bindings(false));
    }

    static void open() {
        MapUi.openDocument(ID, bindings(true));
    }

    private static List<Path> files(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var walk = Files.walk(dir)) {
            return walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList();
        } catch (NoSuchFileException ignored) {
            return List.of();
        }
    }

    private static long safeSize(Path file) throws IOException {
        try {
            return Files.size(file);
        } catch (NoSuchFileException ignored) {
            return 0L;
        }
    }

    private static Path backup(MapClient c, String operation, String id) throws IOException {
        Path dir = c.root().resolve("backups");
        Files.createDirectories(dir);
        return dir.resolve(operation + "-" + id + "-" + UUID.randomUUID() + ".zip");
    }

    private static void flush(MapClient c) throws IOException {
        var result = c.terrain().flushResult();
        if (!result.success()) {
            throw new IOException(text("flush_failed", "Terrain could not be saved; data remains in memory") + ": " + result.error());
        }
    }

    private static String bytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1L << 20) return String.format(Locale.ROOT, "%.1f KB", b / 1024.0);
        if (b < 1L << 30) return String.format(Locale.ROOT, "%.1f MB", b / 1048576.0);
        return String.format(Locale.ROOT, "%.2f GB", b / 1073741824.0);
    }

    static Usage computeUsage(Path root, String profileId, List<String> instanceIds) throws IOException {
        long terrainBytes = 0;
        long waypointBytes = 0;
        long backupBytes = 0;
        for (String id : instanceIds) {
            for (Path f : files(TerrainLayout.terrainOwnerDir(root, id))) {
                terrainBytes += safeSize(f);
            }
            for (Path f : files(TerrainLayout.renderTilesOwnerDir(root, id))) {
                if (f.getFileName().toString().endsWith(".tile")) {
                    terrainBytes += safeSize(f);
                }
            }
            for (Path f : files(TerrainLayout.instanceDir(root, id))) {
                String n = f.getFileName().toString();
                if (n.endsWith(".bak")) {
                    backupBytes += safeSize(f);
                } else if ("waypoints.json".equals(n)) {
                    waypointBytes += safeSize(f);
                }
            }
        }
        for (Path f : files(root.resolve("backups"))) {
            if (!f.getFileName().toString().endsWith(".zip")) continue;
            try (ZipFile zip = new ZipFile(f.toFile())) {
                var entry = zip.getEntry("profiles.json");
                if (entry != null && entry.getSize() >= 0 && entry.getSize() < 4_000_000) {
                    try (var in = zip.getInputStream(entry)) {
                        var json = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                                .getAsJsonObject()
                                .getAsJsonArray("data");
                        for (var item : json) {
                            if (item.getAsJsonObject().get("id").getAsString().equals(profileId)) {
                                backupBytes += safeSize(f);
                                break;
                            }
                        }
                    }
                }
            } catch (RuntimeException | IOException ignored) {
                /* unrelated or damaged archive */
            }
        }
        return new Usage(terrainBytes, waypointBytes, backupBytes);
    }

    private static BindingContext bindings(boolean live) {
        class State {
            boolean managing = false;
            String profile = "";
            String instance = "";
            String source = "";
            String profileName = "";
            String instanceName = "";
            String archive = "";
            String status = "";
            String usage = "";
            String confirmation = "";
            String snapshot = "";
            String binding = "";
            private final AtomicLong usageRequestId = new AtomicLong();

            State() {
                if (live) {
                    try {
                        var c = MapClient.get();
                        if (c.profile() != null) profile = c.profile().id;
                        if (c.instance() != null) instance = c.instance().id;
                        syncNames();
                        refresh();
                    } catch (Exception e) {
                        status = String.valueOf(e.getMessage());
                    }
                } else {
                    profile = "preview-profile";
                    instance = "preview-instance";
                    profileName = "Example";
                    instanceName = "World";
                    usage = Component.translatable("yangworldmap.ui.usage_line", "0 B", "0 B", "0 B").getString();
                }
            }

            List<WorldProfile> all() throws IOException {
                return MapClient.get().data().profiles();
            }

            WorldProfile selected() throws IOException {
                return all().stream()
                        .filter(p -> p.id.equals(profile))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(text("select_profile", "Select a profile")));
            }

            MapInstance selectedInstance() throws IOException {
                return selected().instances.stream()
                        .filter(i -> i.id.equals(instance))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(text("select_instance", "Select an instance")));
            }

            void syncNames() throws IOException {
                var p = all().stream().filter(x -> x.id.equals(profile)).findFirst().orElse(null);
                profileName = p == null ? "" : p.name;
                instanceName = p == null ? "" : p.instances.stream()
                        .filter(i -> i.id.equals(instance))
                        .map(i -> i.name)
                        .findFirst()
                        .orElse("");
            }

            void reset() {
                confirmation = "";
                snapshot = "";
                binding = "";
            }

            void error(Exception e) {
                reset();
                status = String.valueOf(e.getMessage());
            }

            List<Map<String, Object>> options(boolean instances, boolean sources) {
                if (!live) {
                    return instances
                            ? List.of(Map.of("value", "preview-instance", "label", Component.literal("World")))
                            : List.of(Map.of("value", "preview-profile", "label", Component.literal("Example")));
                }
                try {
                    if (instances) {
                        return selected().instances.stream()
                                .map(i -> Map.<String, Object>of("value", i.id, "label", Component.literal(i.name)))
                                .toList();
                    }
                    return all().stream()
                            .filter(p -> !sources || !p.id.equals(profile))
                            .map(p -> Map.<String, Object>of("value", p.id, "label", Component.literal(p.name)))
                            .toList();
                } catch (Exception e) {
                    return List.of();
                }
            }

            String details(WorldProfile p, boolean paths) throws Exception {
                StringBuilder out = new StringBuilder(p.name)
                        .append('\n')
                        .append(text("profile_bindings", "Bindings"))
                        .append(": ")
                        .append(p.bindings)
                        .append('\n');
                var c = MapClient.get();
                for (var i : p.instances) {
                    out.append("\n")
                            .append(i.name)
                            .append(" · ")
                            .append(String.join(", ", i.fingerprints.keySet()))
                            .append('\n');
                    for (var w : c.data().loadWaypoints(i.id)) {
                        out.append("  ")
                                .append(w.name)
                                .append(" ( ")
                                .append(UiLabels.dimension(w.dimension))
                                .append(" )\n");
                    }
                    if (paths) {
                        for (Path f : files(TerrainLayout.instanceDir(c.root(), i.id))) {
                            out.append("  ").append(f.getFileName()).append('\n');
                        }
                        Path terrain = TerrainLayout.terrainOwnerDir(c.root(), i.id);
                        long surface = 0;
                        long cave = 0;
                        for (Path f : files(terrain)) {
                            if (terrain.relativize(f).toString().replace('\\', '/').contains("/surface/")) surface++;
                            else cave++;
                        }
                        out.append("  ")
                                .append(text("usage_surface", "Surface"))
                                .append(": ")
                                .append(surface)
                                .append("; ")
                                .append(text("usage_cave", "Cave"))
                                .append(": ")
                                .append(cave)
                                .append('\n');
                    }
                }
                return out.toString();
            }

            void refresh() throws Exception {
                if (!live) return;
                var c = MapClient.get();
                var p = all().stream().filter(x -> x.id.equals(profile)).findFirst().orElse(null);
                if (p == null) {
                    usageRequestId.incrementAndGet();
                    usage = "";
                    return;
                }
                Path root = c.root();
                String profileId = p.id;
                List<String> instanceIds = p.instances.stream().map(i -> i.id).toList();
                long requestId = usageRequestId.incrementAndGet();
                if (usage.isEmpty()) {
                    usage = text("usage_calculating", "...");
                }
                USAGE_EXECUTOR.submit(() -> {
                    if (requestId != usageRequestId.get()) return;
                    Minecraft mc = Minecraft.getInstance();
                    try {
                        Usage computed = computeUsage(root, profileId, instanceIds);
                        if (mc == null) return;
                        mc.execute(() -> {
                            if (requestId != usageRequestId.get() || !profileId.equals(profile)) return;
                            usage = Component.translatable(
                                    "yangworldmap.ui.usage_line",
                                    bytes(computed.terrainBytes()),
                                    bytes(computed.waypointBytes()),
                                    bytes(computed.backupBytes())).getString();
                        });
                    } catch (IOException | RuntimeException ex) {
                        YangWorldMap.LOGGER.debug("Failed to calculate profile usage for {}", profileId, ex);
                        if (mc != null) {
                            mc.execute(() -> {
                                if (requestId == usageRequestId.get() && profileId.equals(profile)) {
                                    usage = "";
                                }
                            });
                        }
                    }
                });
            }

            String headline() {
                if (!live) return Component.translatable("yangworldmap.ui.headline_active", "Example", "World").getString();
                var c = MapClient.get();
                if (c.profile() != null && c.instance() != null && c.active()) {
                    return Component.translatable("yangworldmap.ui.headline_active", c.profile().name, c.instance().name).getString();
                }
                return t(c.identityChoiceReason().isEmpty() && c.profile() == null ? "headline_none" : "headline_choose").getString();
            }
        }

        State s = new State();
        return BindingContext.builder(SCHEMA)
                .value("profiles", List.class, () -> s.options(false, false))
                .value("instances", List.class, () -> s.options(true, false))
                .value("sources", List.class, () -> s.options(false, true))
                .value("profile", String.class, MutableValue.of(() -> s.profile, v -> {
                    String next = Objects.toString(v, "");
                    if (Objects.equals(s.profile, next)) return;
                    s.profile = next;
                    s.instance = "";
                    s.source = "";
                    s.usage = "";
                    s.reset();
                    if (live) {
                        try {
                            var p = s.all().stream().filter(x -> x.id.equals(s.profile)).findFirst().orElse(null);
                            if (p != null && p.instances.size() == 1) s.instance = p.instances.get(0).id;
                            s.syncNames();
                            s.refresh();
                        } catch (Exception e) {
                            s.error(e);
                        }
                    }
                }))
                .value("instance", String.class, MutableValue.of(() -> s.instance, v -> {
                    s.instance = v;
                    s.reset();
                    if (live) {
                        try {
                            s.syncNames();
                        } catch (Exception e) {
                            s.error(e);
                        }
                    }
                }))
                .value("source", String.class, MutableValue.of(() -> s.source, v -> {
                    s.source = v;
                    s.reset();
                }))
                .value("profileName", String.class, MutableValue.of(() -> s.profileName, v -> s.profileName = v))
                .value("instanceName", String.class, MutableValue.of(() -> s.instanceName, v -> s.instanceName = v))
                .value("archive", String.class, MutableValue.of(() -> s.archive, v -> s.archive = v))
                .value("status", String.class, () -> {
                    String reason = live ? MapClient.get().identityChoiceReason() : "";
                    String body = s.status.isEmpty() ? t("profiles_hint").getString() : s.status;
                    return reason.isEmpty() ? body : reason + "\n" + body;
                })
                .value("usage", String.class, () -> s.usage)
                .value("headline", String.class, s::headline)
                .value("modeLabel", String.class, () -> t(s.managing ? "back" : "manage").getString())
                .value("managing", Boolean.class, () -> s.managing)
                .value("browsing", Boolean.class, () -> !s.managing)
                .action("toggleMode", a -> s.managing = !s.managing)
                .action("rename", a -> {
                    if (!live) return;
                    try {
                        boolean any = false;
                        var p = s.selected();
                        String pn = s.profileName.trim();
                        String oldPn = p.name;
                        if (!pn.isEmpty() && !pn.equals(p.name)) {
                            p.name = pn;
                            any = true;
                        }
                        var i = p.instances.stream().filter(x -> x.id.equals(s.instance)).findFirst().orElse(null);
                        String in = s.instanceName.trim();
                        String oldIn = i == null ? null : i.name;
                        if (i != null && !in.isEmpty() && !in.equals(i.name)) {
                            i.name = in;
                            any = true;
                        }
                        if (any) {
                            try {
                                MapClient.get().data().saveProfiles();
                            } catch (Exception e) {
                                p.name = oldPn;
                                if (i != null) i.name = oldIn;
                                throw e;
                            }
                        }
                        s.reset();
                        s.syncNames();
                        s.status = t(any ? "saved" : "no_changes").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .value("progress", Double.class, () -> {
                    if (!live) return 0.0;
                    var p = MapClient.get().terrain().backfillProgress();
                    return p.total() == 0 ? 0.0 : Math.min(1.0, (double) p.completed() / p.total());
                })
                .value("backfill", String.class, () -> {
                    if (!live) return Component.translatable("yangworldmap.ui.backfill_progress", 0, 0, 0, 0).getString();
                    var p = MapClient.get().terrain().backfillProgress();
                    return Component.translatable("yangworldmap.ui.backfill_progress",
                            p.completed(), p.total(), p.imported(), p.errors()).getString();
                })
                .action("choose", a -> {
                    if (!live) return;
                    try {
                        s.selectedInstance();
                        MapClient.get().chooseInstance(s.profile, s.instance);
                        if (MapClient.get().active()) UiWindows.closeActive();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("create", a -> {
                    if (!live) return;
                    try {
                        var current = MapClient.get().profile();
                        if (!s.profile.isEmpty() && (current == null || !current.id.equals(s.profile))) {
                            throw new IllegalStateException(text("bind_before_create", "Bind the selected profile before creating an instance"));
                        }
                        MapClient.get().createInstance(s.instanceName);
                        if (MapClient.get().active()) UiWindows.closeActive();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("skip", a -> {
                    if (live) {
                        MapClient.get().skipRecording();
                        UiWindows.closeActive();
                    }
                })
                .action("renameProfile", a -> {
                    if (!live) return;
                    try {
                        var p = s.selected();
                        String name = s.profileName.trim();
                        if (name.isEmpty()) throw new IllegalArgumentException(text("name_required", "Name is required"));
                        String old = p.name;
                        p.name = name;
                        try {
                            MapClient.get().data().saveProfiles();
                        } catch (Exception e) {
                            p.name = old;
                            throw e;
                        }
                        s.reset();
                        s.refresh();
                        s.status = t("saved").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("renameInstance", a -> {
                    if (!live) return;
                    try {
                        var i = s.selectedInstance();
                        String name = s.instanceName.trim();
                        if (name.isEmpty()) throw new IllegalArgumentException(text("name_required", "Name is required"));
                        String old = i.name;
                        i.name = name;
                        try {
                            MapClient.get().data().saveProfiles();
                        } catch (Exception e) {
                            i.name = old;
                            throw e;
                        }
                        s.reset();
                        s.refresh();
                        s.status = t("saved").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("bind", a -> {
                    if (!live) return;
                    try {
                        var c = MapClient.get();
                        var p = s.selected();
                        String binding = c.profileBinding();
                        if (binding == null || binding.isBlank()) {
                            throw new IllegalStateException(text("no_binding", "No current world connection"));
                        }
                        String owners = String.join(", ", s.all().stream()
                                .filter(old -> old.bindings.contains(binding))
                                .map(old -> old.name)
                                .toList());
                        String detail = text("current_binding", "Current connection") + ": " + binding + "\n"
                                + text("binding_owner", "Current profile") + ": " + owners + "\n"
                                + s.details(p, false);
                        String token = p.id + "|" + binding + "|" + detail;
                        if (!"bind".equals(s.confirmation) || !s.snapshot.equals(token)) {
                            s.confirmation = "bind";
                            s.snapshot = token;
                            s.binding = binding;
                            s.status = text("bind_confirm", "Preview: bind this connection to the profile. Press Bind again to confirm and back up.")
                                    + "\n" + detail;
                            return;
                        }
                        flush(c);
                        for (var old : s.all()) {
                            if (old == p || old.bindings.contains(binding)) {
                                c.data().exportProfile(old, backup(c, "bind", old.id));
                            }
                        }
                        c.bindProfile(p.id);
                        s.reset();
                        s.refresh();
                        s.status = t("saved").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("previewMerge", a -> {
                    if (!live) return;
                    try {
                        var target = s.selected();
                        var source = s.all().stream()
                                .filter(p -> p.id.equals(s.source))
                                .findFirst()
                                .orElseThrow(() -> new IllegalArgumentException(t("select_source").getString()));
                        if (target == source) {
                            throw new IllegalArgumentException(text("different_profiles", "Choose different profiles"));
                        }
                        var preview = MapClient.get().data().previewMerge(target, source);
                        String detail = s.details(target, false) + "\n" + s.details(source, false);
                        s.confirmation = "merge";
                        s.snapshot = target.id + "|" + source.id + "|" + preview + "|" + detail;
                        s.status = text("merge_preview_details", "Merge preview") + "\n" + detail + "\n"
                                + text("duplicate_bindings", "Duplicate bindings") + ": " + preview.duplicateBindings() + "\n"
                                + text("duplicate_instances", "Duplicate instances") + ": " + preview.duplicateInstanceIds();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("merge", a -> {
                    if (!live) return;
                    try {
                        var c = MapClient.get();
                        var target = s.selected();
                        var source = s.all().stream()
                                .filter(p -> p.id.equals(s.source))
                                .findFirst()
                                .orElseThrow(() -> new IllegalArgumentException(t("select_source").getString()));
                        String detail = s.details(target, false) + "\n" + s.details(source, false);
                        if (!"merge".equals(s.confirmation)
                                || !s.snapshot.equals(target.id + "|" + source.id + "|" + c.data().previewMerge(target, source) + "|" + detail)) {
                            throw new IllegalStateException(text("preview_first", "Preview first"));
                        }
                        if (c.profile() == source) {
                            throw new IllegalStateException(text("merge_active_source", "Select another active profile before merging this source"));
                        }
                        flush(c);
                        c.data().merge(target, source, backup(c, "merge", target.id));
                        s.reset();
                        s.source = "";
                        s.refresh();
                        s.status = t("saved").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("import", a -> {
                    if (!live) return;
                    try {
                        if (s.archive == null || s.archive.isBlank()) {
                            throw new IllegalArgumentException(t("archive_required").getString());
                        }
                        MapClient.get().data().importArchive(Path.of(s.archive.trim()));
                        s.reset();
                        s.refresh();
                        s.status = t("saved").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("export", a -> {
                    if (!live) return;
                    try {
                        if (s.archive == null || s.archive.isBlank()) {
                            throw new IllegalArgumentException(t("archive_required").getString());
                        }
                        var c = MapClient.get();
                        var p = s.selected();
                        flush(c);
                        c.data().exportProfile(p, Path.of(s.archive.trim()));
                        s.refresh();
                        s.status = t("saved").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("backfill", a -> {
                    if (!live) return;
                    try {
                        var c = MapClient.get();
                        var i = s.selectedInstance();
                        if (c.instance() != i || !c.active()) {
                            throw new IllegalStateException(text("backfill_active_instance", "Choose the current active instance for backfill"));
                        }
                        c.terrain().startBackfill().whenComplete((ignored, error) -> Minecraft.getInstance().execute(() -> {
                            String msg = error != null ? moe.liar.yangworldmap.core.Failures.message(error) : "";
                            if (msg.isEmpty()) msg = c.terrain().backfill().lastMessage();
                            if (!msg.isEmpty()) s.status = msg;
                        }));
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("cancelBackfill", a -> {
                    if (live) MapClient.get().terrain().cancelBackfill();
                })
                .action("clearCache", a -> {
                    if (!live) return;
                    try {
                        var i = s.selectedInstance();
                        if (!"cache".equals(s.confirmation) || !s.snapshot.equals(i.id)) {
                            s.confirmation = "cache";
                            s.snapshot = i.id;
                            s.status = text("clear_cache_confirm", "Press Clear cache again to confirm. Waypoints and personal data are kept.")
                                    + "\n" + i.name;
                            return;
                        }
                        flush(MapClient.get());
                        MapClient.get().terrain().clearCache(i.id);
                        s.reset();
                        s.refresh();
                        s.status = MapClient.get().terrain().status();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("deleteProfile", a -> {
                    if (!live) return;
                    try {
                        var c = MapClient.get();
                        var p = s.selected();
                        String detail = s.details(p, true);
                        String token = p.id + "|" + detail;
                        if (!"delete".equals(s.confirmation) || !s.snapshot.equals(token)) {
                            s.confirmation = "delete";
                            s.snapshot = token;
                            s.status = text("delete_profile_confirm", "All listed profile data will be deleted after a backup. Press Delete again to confirm.")
                                    + "\n" + detail;
                            return;
                        }
                        c.deleteProfile(p, backup(c, "delete", p.id));
                        s.reset();
                        s.profile = "";
                        s.instance = "";
                        s.syncNames();
                        s.refresh();
                        s.status = t("saved").getString();
                    } catch (Exception e) {
                        s.error(e);
                    }
                })
                .action("refreshUsage", a -> {
                    if (live) {
                        try {
                            s.refresh();
                        } catch (Exception e) {
                            s.error(e);
                        }
                    }
                })
                .build();
    }
}
