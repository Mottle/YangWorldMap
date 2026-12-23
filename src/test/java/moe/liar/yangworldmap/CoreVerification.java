package moe.liar.yangworldmap;

import moe.liar.yangworldmap.config.*;
import moe.liar.yangworldmap.core.*;
import moe.liar.yangworldmap.storage.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Integration checks run without a graphics context or a Minecraft world. */
public final class CoreVerification {
    private static int checks;
    private static void check(boolean condition, String message) {
        checks++; if (!condition) throw new AssertionError(message);
    }
    private static void refuses(Throwing action, String message) throws Exception {
        boolean refused = false;
        try { action.run(); } catch (IOException | IllegalArgumentException | IllegalStateException ex) { refused = true; }
        check(refused, message);
    }
    @FunctionalInterface private interface Throwing { void run() throws Exception; }
    public static void main(String[] args) throws Exception {
        Path temporary = Files.createTempDirectory("yangworldmap-verification-");
        try {
            coordinates(); navigation(); deaths(); pages(); retries(); gpuBudget(); cpuBudget(); localIdentity(temporary.resolve("identity")); persistence(temporary.resolve("data")); policy(temporary.resolve("config"));
            System.out.println("YangWorldMap: " + checks + " core integration checks passed.");
        } finally {
            try (var paths = Files.walk(temporary)) { for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
        }
    }
    private static void coordinates() {
        var p = Coordinates.parse("x:120 z:-350").orElseThrow();
        check(p.x()==120 && p.z()==-350 && p.y()==null,"Unknown Y must remain unknown");
        p = Coordinates.parse("[YWM] Home x:120 y:64 z:-350 dim:example:moon").orElseThrow();
        check(p.y()==64 && p.dimension().equals("example:moon"),"Shared point dimension and height");
        p = Coordinates.parse("120 64 -350").orElseThrow();
        check(p.x()==120 && p.y()==64 && p.z()==-350,"XYZ coordinate order");
        check(Coordinates.parse("x:1 x:2 z:3").isEmpty(),"Ambiguous duplicate fields rejected");
        check(Coordinates.parse("version 1.2.3").isEmpty(),"Unrelated numbers rejected");
        check(Math.floorDiv(-1,512)==-1 && Math.floorMod(-1,512)==511,"Negative region boundary");
        p=Coordinates.parseChat("<Alex> meet me at 120 64 -350 by the river").orElseThrow();
        check(p.x()==120 && p.y()==64 && p.z()==-350,"Chat extracts XYZ from sender-prefixed prose");
        p=Coordinates.parseChat("<Alex> home x:120 z:-350").orElseThrow();
        check(p.y()==null && p.z()==-350,"Labelled chat preserves unknown height");
        check(Coordinates.parseChat("<Alex> version 1.2.3").isEmpty(),"Chat rejects version numbers");
        check(Coordinates.parseChat("12 34").isEmpty(),"Chat does not infer unlabelled two-number coordinates");
        check(Coordinates.parseChat("1 2 3 4").isEmpty(),"Chat rejects a four-number list");
        check(Coordinates.parseChat("1 2 3 or 4 5 6").isEmpty(),"Chat rejects ambiguous multiple positions");
        check(Coordinates.parseChat("x:30000001 z:0").isEmpty(),"Chat rejects coordinates beyond world boundary");
        p=Coordinates.parse("10\t20\t30").orElseThrow();
        check(p.x()==10 && p.y()==20 && p.z()==30,"Tab-separated coordinates parse cleanly");
        p=Coordinates.parse("x:1 z:2 dim:MINECRAFT:THE_END.").orElseThrow();
        check("minecraft:the_end".equals(p.dimension()),"Dimension normalizes to lowercase and trims trailing period");
    }
    private static void navigation() {
        Navigation n = new Navigation(); Waypoint p = new Waypoint(); p.x = 100; p.z = -100; p.y = 20d;
        n.setTarget(p);
        check(!n.update("minecraft:the_nether",100,20,-100),"No cross-dimension arrival");
        check(!n.update(p.dimension,100,50,-100),"Vertical arrival constraint");
        check(n.update(p.dimension,102,22,-102) && n.target()==null && n.targetDimension()==null,"Arrival clears target and dimension once");
        check(!n.update(p.dimension,102,22,-102),"Arrival not repeated");
        p.y = null; n.setTarget(p);
        check(n.update(p.dimension,100,200,-100),"Unknown Y arrival uses horizontal distance");
        boolean[] allowed={true}; n.setGate(()->allowed[0]); n.setTarget(p); allowed[0]=false;
        check(n.target()==null,"Disabling navigation clears existing target at all consumers");
        n.setTarget(p); check(n.target()==null,"Direct UI target setters cannot bypass navigation gate");
        allowed[0]=true; n.setTarget(p); check(n.target()==p,"Navigation recovers after restriction is lifted");
    }
    private static void persistence(Path root) throws Exception {
        WorldDataStore s = new WorldDataStore(root);
        WorldProfile a=s.createProfile("A","address:a:25565"), b=s.createProfile("B","address:b:25565");
        MapInstance ai=s.createInstance(a,"A1"), bi=s.createInstance(b,"B1");
        s.addFingerprint(ai,"minecraft:overworld","fingerprint-one"); s.saveProfiles();
        Waypoint p=new Waypoint(); p.name="Home"; p.x=-513; p.y=null;
        s.saveWaypoints(ai.id,new ArrayList<>(List.of(p)));
        check(s.loadWaypoints(bi.id).isEmpty(),"Different profiles do not share points");
        check(new WorldDataStore(root).loadWaypoints(ai.id).getFirst().y==null,"Unknown Y survives restart");
        p.name="New home"; s.saveWaypoints(ai.id,List.of(p));
        Path main=root.resolve("instances").resolve(ai.id).resolve("waypoints.json");
        Files.writeString(main,"broken"); s.restoreBackup(ai.id,"waypoints");
        check(s.loadWaypoints(ai.id).getFirst().name.equals("Home"),"Corrupt primary recovers previous complete backup");
        byte[] future="{\"version\":999,\"data\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(main,future);
        refuses(() -> s.loadWaypoints(ai.id),"Unknown version not interpreted");
        refuses(() -> s.saveWaypoints(ai.id,List.of(p)),"Unknown version not overwritten");
        check(Arrays.equals(future,Files.readAllBytes(main)),"Unknown version bytes preserved");
        Path malicious=root.resolve("unsafe.zip");
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(malicious))) { zip.putNextEntry(new ZipEntry("../outside.txt")); zip.write(1); zip.closeEntry(); }
        refuses(() -> s.importArchive(malicious),"Archive path traversal rejected");
        check(!Files.exists(root.getParent().resolve("outside.txt")),"Archive cannot escape target");
        StringWriter out=new StringWriter(); WaypointExchange.exportCsv(List.of(p),out);
        check(WaypointExchange.importCsv(new StringReader(out.toString())).getFirst().name.equals(p.name),"CSV import/export roundtrip");
        List<Waypoint> deaths=new ArrayList<>(); WaypointManager manager=new WaypointManager(deaths);
        manager.recordDeath("same-event","Death",p.dimension,1,2,3,1000,10);
        manager.recordDeath("same-event","Death",p.dimension,1,2,3,1000,10);
        check(deaths.size()==1,"Repeated death event deduplicated");
        manager.delete(List.of(deaths.getFirst().id),2000); manager.restore(List.of(deaths.getFirst().id),3000);
        check(manager.active().size()==1,"Deleted waypoint can be restored");
        Waypoint secondDeath = manager.recordDeath("tie-event","Death 2",p.dimension,4,5,6,1000,1);
        check(WaypointManager.GROUP_DEATHS.equals(secondDeath.group),"Same-timestamp new death stays active when retain=1");
        MapInstance clean=s.createInstance(b,"Clean"); s.saveProfiles();
        s.saveWaypoints(clean.id,List.of(p));
        Path cleanFile=root.resolve("instances").resolve(clean.id).resolve("waypoints.json");
        Path backup=cleanFile.resolveSibling("waypoints.json.bak");
        byte[] original=Files.readAllBytes(cleanFile);
        Files.writeString(backup,"{\"version\":1,\"data\":{}}");
        refuses(() -> s.restoreBackup(clean.id,"waypoints"),"Malformed backup data type rejected before replacement");
        check(Arrays.equals(original,Files.readAllBytes(cleanFile)),"Rejected backup leaves primary unchanged");
        Files.write(backup,original);
        Files.writeString(cleanFile,"{\"version\":1,\"data\":[null]}");
        refuses(()->s.loadWaypoints(clean.id),"Ordinary waypoint reads reject null elements before activation");
        refuses(()->s.saveWaypoints(clean.id,List.of(p)),"Saving over structurally corrupt primary cannot destroy a good backup");
        check(Arrays.equals(original,Files.readAllBytes(backup)),"Good backup survives a structurally corrupt primary");
        s.restoreBackup(clean.id,"waypoints");
        s.saveGroups(clean.id,List.of(new WaypointManager.Group("Home")));
        Path groupFile=cleanFile.resolveSibling("groups.json");
        Files.writeString(groupFile,"{\"version\":1,\"data\":[null]}");
        refuses(()->s.loadGroups(clean.id),"Ordinary group reads reject null elements");
        Path trackFile=cleanFile.resolveSibling("track.json");
        Files.writeString(trackFile,"{\"version\":1,\"data\":{\"segments\":null}}");
        refuses(()->s.loadTrack(clean.id),"Ordinary track reads reject null segments");
        Files.delete(groupFile);Files.delete(trackFile);
        refuses(() -> s.exportProfile(b,cleanFile.getParent().resolve("self.zip")),"Archive cannot include its own temporary output");
        Waypoint entrance=new Waypoint(),exit=new Waypoint(); entrance.dimension="minecraft:overworld"; exit.dimension="minecraft:the_nether";
        entrance.linkedPortalId=exit.id; exit.linkedPortalId=entrance.id;
        List<Waypoint> imported=new ArrayList<>();
        var preview=WaypointExchange.preview(List.of(entrance,exit),List.of());
        WaypointExchange.append(preview,List.of(0,1),imported);
        check(imported.size()==2 && imported.get(0).linkedPortalId.equals(imported.get(1).id) && imported.get(1).linkedPortalId.equals(imported.get(0).id),"Imported portal pairs refer to new IDs");
        WorldProfile migrated=s.createProfile("Migration","address:migration:25565"); MapInstance mi=s.createInstance(migrated,"Map"); s.saveProfiles();
        s.saveWaypoints(mi.id,List.of(entrance,exit));
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(mi.id.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String dimensionHash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest("minecraft:overworld".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Path terrain=root.resolve("terrain").resolve(hash).resolve(dimensionHash).resolve("surface").resolve("-1_0.ywm");
        Files.createDirectories(terrain.getParent()); byte[] terrainBytes={1,2,3,4}; Files.write(terrain,terrainBytes);
        Files.write(cleanFile.getParent().resolve(".DS_Store"), new byte[]{0});
        Files.write(cleanFile.getParent().resolve("temp.tmp"), new byte[]{0});
        Path archive=root.resolve("migration.zip"); s.exportProfile(migrated,archive);
        Path destination=root.resolve("imported"); WorldDataStore migratedStore=new WorldDataStore(destination); migratedStore.importArchive(archive);
        check(Arrays.equals(terrainBytes,Files.readAllBytes(destination.resolve("terrain").resolve(hash).resolve(dimensionHash).resolve("surface/-1_0.ywm"))),"Full profile migration includes recorded terrain");

        Files.writeString(cleanFile,"{\"data\":[]}");
        s.restoreBackup(clean.id,"waypoints");
        check("New home".equals(s.loadWaypoints(clean.id).getFirst().name),"Missing version field recovers from backup");

        Path extraZip = root.resolve("extra.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(extraZip))) {
            zip.putNextEntry(new ZipEntry("profiles.json"));
            zip.write("{\"version\":1,\"data\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("instances/id1/extra.txt"));
            zip.write(1);
            zip.closeEntry();
        }
        refuses(() -> s.importArchive(extraZip), "Non-allowlisted instance file rejected on import");
    }
    private static void deaths() {
        DeathTracker tracker=new DeathTracker();
        check(tracker.update(false,false,true).createdEventId()==null,"A delayed death screen does not create premature death records");
        String first=tracker.update(false,true,true).createdEventId();
        check(first!=null&&tracker.update(false,true,true).createdEventId()==null,"Repeated death-screen ticks share one event");
        check(first.equals(tracker.update(true,false,true).revivedEventId()),"Revival emits its event once independently of disk persistence");
        check(tracker.update(true,false,true).revivedEventId()==null,"Save retries cannot repeat revival navigation");
        String second=tracker.update(false,true,true).createdEventId();
        check(second!=null&&!first.equals(second),"A second death records a new event while the first save is pending");
        DeathTracker reconnected=new DeathTracker();reconnected.restore(second);
        check(reconnected.update(false,true,true).createdEventId()==null,"Restoring a pending death prevents reconnect duplication");
        check(second.equals(reconnected.update(true,false,true).revivedEventId()),"Restored death navigates once after revival");
    }
    private static void pages() throws Exception {
        moe.liar.yangworldmap.server.JsonPagesVerification.run();
        check(true,"Linear JSON pagination preserves Unicode, boundaries and empty snapshots");
        PageAssembler<Integer> pages=new PageAssembler<>(128,128);
        check(pages.accept(1,1,2,List.of(64,65)).isEmpty(),"Partial public snapshots never replace visible data");
        check(pages.accept(1,0,2,List.of(1,2)).orElseThrow().equals(List.of(1,2,64,65)),"Out-of-order snapshot pages assemble in page order");
        check(pages.accept(1,0,2,List.of(1,2)).isEmpty(),"Duplicate completed pages do not reapply snapshots");
        check(pages.accept(0,0,1,List.of(99)).isEmpty(),"Stale snapshots cannot overwrite newer data");
        check(pages.accept(2,0,1,List.of()).orElseThrow().isEmpty(),"Empty snapshot clears public data");
        pages.clear();List<Integer> full=java.util.stream.IntStream.range(0,128).boxed().toList();
        check(pages.accept(1,0,1,full).orElseThrow().size()==128,"Public data supports all 128 entries irrespective of JSON page count");
        refuses(()->pages.accept(2,0,129,List.of(1)),"Snapshot page count is bounded");
        refuses(()->pages.accept(3,0,1,java.util.stream.IntStream.range(0,129).boxed().toList()),"Snapshot total item count is bounded");
        pages.clear();
        check(pages.accept(Long.MIN_VALUE,0,1,List.of(7)).orElseThrow().equals(List.of(7)),"First page sequence accepts Long.MIN_VALUE");
    }
    private static void retries() {
        RetryBackoff<String> retries=new RetryBackoff<>(2,250,1000);
        check(retries.ready("tile",0),"A new isometric tile can be scheduled immediately");
        retries.failed("tile",0);check(!retries.ready("tile",249)&&retries.ready("tile",250),"Failed isometric work waits instead of retrying every frame");
        retries.failed("tile",250);check(!retries.ready("tile",749)&&retries.ready("tile",750),"Repeated budget failures increase retry delay");
        check(retries.ready("new-content-revision",251),"Changed tile content is not blocked by an old failure");
        retries.succeeded("tile");check(retries.ready("tile",251),"Successful tiles clear backoff state");
        retries.failed("tile",1000);retries.clear();check(retries.ready("tile",1001),"Closing a world clears retry keys and their references");
        retries.failed("wrap",Long.MAX_VALUE-10);
        check(!retries.ready("wrap",Long.MAX_VALUE) && !retries.ready("wrap",Long.MIN_VALUE) && retries.ready("wrap",Long.MIN_VALUE+240),"RetryBackoff handles nanoTime sign wrap cleanly");
    }
    private static void gpuBudget() {
        var planar=new Object();var minimap=new Object();var iso=new Object();
        moe.liar.yangworldmap.cache.GpuBudget.setLimit(10);
        moe.liar.yangworldmap.cache.GpuBudget.register(planar,1,()->moe.liar.yangworldmap.cache.GpuBudget.release(planar));
        moe.liar.yangworldmap.cache.GpuBudget.register(minimap,3,()->moe.liar.yangworldmap.cache.GpuBudget.release(minimap));
        check(moe.liar.yangworldmap.cache.GpuBudget.reserve(planar,8),"Planar map reserves shared texture budget");
        moe.liar.yangworldmap.cache.GpuBudget.pin(planar);
        check(!moe.liar.yangworldmap.cache.GpuBudget.reserve(minimap,4),"In-use planar textures cannot be evicted during drawing");
        moe.liar.yangworldmap.cache.GpuBudget.unpin(planar);
        check(moe.liar.yangworldmap.cache.GpuBudget.reserve(minimap,4)&&moe.liar.yangworldmap.cache.GpuBudget.usedBytes()==4,"Minimap can evict inactive planar textures across caches");
        moe.liar.yangworldmap.cache.GpuBudget.register(iso,0,()->moe.liar.yangworldmap.cache.GpuBudget.release(iso));
        moe.liar.yangworldmap.cache.GpuBudget.reserve(iso,5);
        moe.liar.yangworldmap.cache.GpuBudget.setLimit(4);
        check(moe.liar.yangworldmap.cache.GpuBudget.usedBytes()==4,"Reducing budget evicts lower-priority isometric textures");
        moe.liar.yangworldmap.cache.GpuBudget.release(planar);moe.liar.yangworldmap.cache.GpuBudget.release(minimap);moe.liar.yangworldmap.cache.GpuBudget.release(iso);
        check(moe.liar.yangworldmap.cache.GpuBudget.usedBytes()==0,"Closing all views releases all reservations");
        moe.liar.yangworldmap.cache.GpuBudget.setLimit(moe.liar.yangworldmap.cache.GpuBudget.LIMIT);
    }
    private static void cpuBudget() {
        var cache=new moe.liar.yangworldmap.cache.TilePixelCache<Object,Void>();Object terrain=new Object();
        moe.liar.yangworldmap.cache.CpuBudget.setLimit(4096);
        check(moe.liar.yangworldmap.cache.CpuBudget.reserve(terrain,2048,null),"Terrain joins shared CPU accounting before isometric pixels");
        Object key=new Object();check(cache.put(key,new int[256],null,null),"Isometric pixels reserve only available shared CPU bytes");
        check(cache.get(key)!=null&&cache.size()==1,"Instance-owned pixel cache retains its data");
        moe.liar.yangworldmap.cache.CpuBudget.setLimit(2048);
        check(cache.size()==0&&moe.liar.yangworldmap.cache.CpuBudget.usedBytes()==2048,"CPU shrink evicts isometric pixels before terrain");
        moe.liar.yangworldmap.cache.CpuBudget.release(terrain);moe.liar.yangworldmap.cache.CpuBudget.setLimit(4096);
        cache.put(key,new int[512],null,null);cache.close();
        check(cache.size()==0&&moe.liar.yangworldmap.cache.CpuBudget.usedBytes()==0,"Closing an isometric view releases pixels and world references");
        check(!cache.put(key,new int[1],null,null),"Closed views cannot repopulate their pixel cache");
        Object loading=new Object(),resident=new Object();
        moe.liar.yangworldmap.cache.CpuBudget.reserve(resident,1024,null);moe.liar.yangworldmap.cache.CpuBudget.reserve(loading,2048,null);
        check(moe.liar.yangworldmap.cache.CpuBudget.transfer(loading,resident,3072,null)&&moe.liar.yangworldmap.cache.CpuBudget.usedBytes()==3072,"Region loading transfers into residency without an unaccounted window");
        moe.liar.yangworldmap.cache.CpuBudget.reserve(loading,1024,null);
        check(!moe.liar.yangworldmap.cache.CpuBudget.transfer(loading,resident,5000,null)&&moe.liar.yangworldmap.cache.CpuBudget.usedBytes()==4096,"Failed memory transfer preserves source and resident reservations");
        moe.liar.yangworldmap.cache.CpuBudget.setLimit(2048);
        check(moe.liar.yangworldmap.cache.CpuBudget.usage().shrinkPending()&&moe.liar.yangworldmap.cache.CpuBudget.usage().effectiveLimitBytes()==4096,"Unflushed memory is reported as pending shrink rather than hidden over-budget usage");
        moe.liar.yangworldmap.cache.CpuBudget.release(loading);moe.liar.yangworldmap.cache.CpuBudget.release(resident);
        check(!moe.liar.yangworldmap.cache.CpuBudget.usage().shrinkPending()&&moe.liar.yangworldmap.cache.CpuBudget.usage().effectiveLimitBytes()==2048,"Budget converges after pending writes release memory");
        moe.liar.yangworldmap.cache.CpuBudget.setLimit(256L<<20);
    }
    private static void localIdentity(Path root)throws Exception {
        Path game=root.resolve("game"),world=root.resolve("world");Files.createDirectories(game);Files.createDirectories(world);
        {
            java.util.function.Function<String,moe.liar.yangworldmap.core.MapInstance> inst=fp->{var i=new moe.liar.yangworldmap.core.MapInstance();i.fingerprints.put("minecraft:overworld",new ArrayList<>(List.of(fp)));return i;};
            String a="v1:111:minecraft:overworld:0:64:0", aMoved="v1:111:minecraft:overworld:50:70:9", b="v1:222:minecraft:overworld:0:64:0";
            String hidden="v1:0:minecraft:overworld:0:64:0", hiddenOther="v1:0:minecraft:overworld:300:64:0";
            check(moe.liar.yangworldmap.client.identity.WorldIdentity.decide(null,false,"minecraft:overworld",a).outcome()==moe.liar.yangworldmap.client.identity.WorldIdentity.Outcome.CREATE,"First visit creates a map without asking");
            check(moe.liar.yangworldmap.client.identity.WorldIdentity.decide(null,false,"minecraft:overworld",null).outcome()==moe.liar.yangworldmap.client.identity.WorldIdentity.Outcome.WAIT,"Missing spawn waits instead of asking");
            var profile=new moe.liar.yangworldmap.core.WorldProfile();var ia=inst.apply(a);var ib=inst.apply(b);profile.instances.add(ia);profile.instances.add(ib);
            var d=moe.liar.yangworldmap.client.identity.WorldIdentity.decide(profile,false,"minecraft:the_nether",b);
            check(d.outcome()==moe.liar.yangworldmap.client.identity.WorldIdentity.Outcome.USE&&d.instance()==ib,"Entering a new dimension reuses the world identified elsewhere");
            d=moe.liar.yangworldmap.client.identity.WorldIdentity.decide(profile,false,"minecraft:overworld",aMoved);
            check(d.outcome()==moe.liar.yangworldmap.client.identity.WorldIdentity.Outcome.USE&&d.instance()==ia,"A moved spawn with the same seed keeps the map");
            check(moe.liar.yangworldmap.client.identity.WorldIdentity.decide(profile,false,"minecraft:overworld","v1:333:minecraft:overworld:0:64:0").outcome()==moe.liar.yangworldmap.client.identity.WorldIdentity.Outcome.CREATE,"A different seed on the same address is a new world");
            d=moe.liar.yangworldmap.client.identity.WorldIdentity.decide(profile,true,"minecraft:overworld","v1:333:minecraft:overworld:0:64:0");
            check(d.outcome()==moe.liar.yangworldmap.client.identity.WorldIdentity.Outcome.USE,"A single-player save always keeps its map");
            var hiddenProfile=new moe.liar.yangworldmap.core.WorldProfile();var lobby=inst.apply(hidden);var survival=inst.apply(hiddenOther);survival.lastUsedAt=5;hiddenProfile.instances.add(lobby);hiddenProfile.instances.add(survival);
            d=moe.liar.yangworldmap.client.identity.WorldIdentity.decide(hiddenProfile,false,"minecraft:the_end",hidden);
            check(d.instance()==lobby,"Hidden seeds still match an identical fingerprint from another dimension");
            d=moe.liar.yangworldmap.client.identity.WorldIdentity.decide(hiddenProfile,false,"minecraft:overworld","v1:0:minecraft:overworld:999:64:0");
            check(d.outcome()==moe.liar.yangworldmap.client.identity.WorldIdentity.Outcome.USE&&d.instance()==survival,"Undecidable hidden seeds fall back to the most recent map instead of blocking");
        }
        var first=moe.liar.yangworldmap.client.identity.LocalWorldIdentity.load(game,world);String original=first.id();
        check(first.change()==moe.liar.yangworldmap.client.identity.LocalWorldIdentity.PathChange.NONE,"First local world records its stable identity");
        Path moved=root.resolve("renamed");Files.move(world,moved);
        var relocation=moe.liar.yangworldmap.client.identity.LocalWorldIdentity.load(game,moved);
        check(relocation.change()==moe.liar.yangworldmap.client.identity.LocalWorldIdentity.PathChange.MOVED,"Renamed existing world requests relocation confirmation");
        relocation.confirm(original);
        check(moe.liar.yangworldmap.client.identity.LocalWorldIdentity.load(game,moved).change()==moe.liar.yangworldmap.client.identity.LocalWorldIdentity.PathChange.NONE,"Confirmed relocation is remembered on reopening");
        Path copy=root.resolve("copy");Files.createDirectories(copy);Files.copy(moved.resolve("yangworldmap-identity.txt"),copy.resolve("yangworldmap-identity.txt"));
        var duplicate=moe.liar.yangworldmap.client.identity.LocalWorldIdentity.load(game,copy);
        check(duplicate.change()==moe.liar.yangworldmap.client.identity.LocalWorldIdentity.PathChange.COPIED,"An existing original path distinguishes a copied save");
        duplicate.confirm(duplicate.newCopyId());
        check(!duplicate.id().equals(original)&&moe.liar.yangworldmap.client.identity.LocalWorldIdentity.load(game,moved).id().equals(original),"Copy confirmation preserves the original world's identity");
        check(moe.liar.yangworldmap.client.identity.LocalWorldIdentity.load(game,copy).change()==moe.liar.yangworldmap.client.identity.LocalWorldIdentity.PathChange.NONE,"Confirmed copy stops requesting selection on every connection");
    }
    private static ServerPolicy.Rule rule(String key,String mode,Object value) {
        ServerPolicy.Rule r=new ServerPolicy.Rule(); r.key=key; r.mode=mode; r.value=value; return r;
    }
    private static void policy(Path root) throws Exception {
        MapSettings settings=new MapSettings(root); ServerPolicy policy=new ServerPolicy();
        var cached=settings.effective("radar.enabled","world","minecraft:overworld");
        check(cached==settings.effective("radar.enabled","world","minecraft:overworld"),"Repeated effective setting queries reuse their evaluated result");
        long revision=settings.revision();settings.setWorld("world","radar.enabled",false);
        check(settings.revision()>revision&&!settings.bool("radar.enabled","world","minecraft:overworld"),"World edits invalidate effective setting cache");
        settings.resetWorld("world","radar.enabled");
        check(settings.bool("radar.enabled","world","minecraft:overworld"),"Reset invalidates cached world overrides");
        var beforePreview=settings.effective("radar.enabled","world","minecraft:overworld");
        long beforeRevision=settings.revision();
        var beforeGlobal=settings.globalValues();
        var beforeWorld=settings.worldValues("world");
        settings.previewPreset("fair_play","world","minecraft:overworld");
        check(settings.effective("radar.enabled","world","minecraft:overworld")==beforePreview
                        && settings.revision()==beforeRevision
                        && settings.globalValues().equals(beforeGlobal)
                        && settings.worldValues("world").equals(beforeWorld),
                "Preset preview does not pollute effective setting cache or mutate maps/revision");
        for(var settingKey : moe.liar.yangworldmap.config.SettingKeys.all()) {
            var def=moe.liar.yangworldmap.config.MapSettings.definitions().get(settingKey.id());
            check(def!=null && def.defaultValue().getClass()==settingKey.type(),
                    "Registered SettingKey matches MapSettings definition: "+settingKey.id());
            check(settings.get(settingKey,null,null)!=null,
                    "Typed SettingKey lookup returns value: "+settingKey.id());
        }
        settings.setWorld("world","radar.enabled",true);
        var globalPreview=settings.previewPreset("fair_play",null,"world","minecraft:overworld").stream()
                .filter(change->change.key().equals("radar.enabled")).findFirst().orElseThrow();
        check(Boolean.FALSE.equals(globalPreview.after())&&Boolean.TRUE.equals(globalPreview.effective().value()),
                "Global preset preview shows the world override while displaying the proposed global value");
        check(settings.localValue(null,"radar.enabled")==null,"Preview leaves global values untouched");
        settings.resetWorld("world","radar.enabled");
        policy.rules.add(rule("waypoint.beams","default",true)); settings.setGlobal("waypoint.beams",false);
        settings.setGlobal("radar.verticalRange",30); settings.setWorld("world","radar.verticalRange",20);
        ServerPolicy.Rule limit=rule("radar.verticalRange","limit",null); limit.max=8; policy.rules.add(limit);
        ServerPolicy.Rule force=rule("radar.enabled","force",false); force.reason="PvP"; policy.rules.add(force);
        settings.setServerPolicy(policy);
        check(!settings.bool("waypoint.beams","world","minecraft:overworld"),"User choice beats server recommendation");
        check(settings.integer("radar.verticalRange","world","minecraft:overworld")==8,"Server clips world override");
        var effective=settings.effective("radar.enabled","world","minecraft:overworld");
        check(effective.locked() && effective.value().equals(false) && effective.reason().equals("PvP"),"Forced values expose lock and reason");
        settings.save(); MapSettings reloaded=new MapSettings(root);
        check(reloaded.bool("radar.enabled","world","minecraft:overworld"),"Connection policy is not written to user settings");
        settings.setPolicyContext("player",List.of(),2);
        check(settings.bool("radar.enabled","world","minecraft:overworld"),"Default OP policy exemption");
        settings.clearServerPolicy();
        check(settings.integer("radar.verticalRange","world","minecraft:overworld")==20,"Disconnect restores world setting");
        settings.applyPreset("fair_play",null);
        check(!settings.bool("radar.enabled",null,"minecraft:overworld") && !settings.bool("cave.enabled",null,"minecraft:overworld"),"Fair play preset controls both features");
        settings.resetGlobal("radar.enabled"); settings.resetGlobal("cave.enabled");
        ServerPolicy scoped=new ServerPolicy();scoped.version=7;scoped.exemptOperators=false;
        ServerPolicy.Rule cave=rule("cave.enabled","force",false);cave.dimension="minecraft:the_nether";scoped.rules.add(cave);
        settings.setServerPolicy(scoped);
        check(settings.bool("cave.enabled","world","minecraft:overworld")&&!settings.bool("cave.enabled","world","minecraft:the_nether"),"Dimension policies do not leak into other dimensions");
        ServerPolicy invalid=new ServerPolicy();invalid.version=8;invalid.exemptOperators=false;
        ServerPolicy.Rule low=rule("radar.verticalRange","limit",null);low.min=20;
        ServerPolicy.Rule high=rule("radar.verticalRange","limit",null);high.max=8;
        invalid.rules.add(low);invalid.rules.add(high);
        refuses(()->settings.setServerPolicy(invalid),"Empty limit intersections reject the entire update");
        check(settings.serverPolicyVersion()==7&&!settings.bool("cave.enabled","world","minecraft:the_nether"),"Rejected update preserves previous valid snapshot");
        ServerPolicy unknown=new ServerPolicy();unknown.version=9;
        unknown.rules.add(rule("extension.unknown","force",false));unknown.rules.add(rule("radar.enabled","future-mode",false));
        settings.setServerPolicy(unknown);
        check(settings.bool("radar.enabled","world","minecraft:overworld"),"Unknown settings and modes do not disable local features");
        settings.setWorld("world","radar.enabled",false);settings.resetWorld("world","radar.enabled");
        check(settings.bool("radar.enabled","world","minecraft:overworld"),"Per-setting reset restores inheritance");

        Path utfRoot = root.resolve("utf8-recover");
        MapSettings base = new MapSettings(utfRoot);
        base.setGlobal("radar.horizontalRange", 256);
        base.save();
        base.save();
        Files.write(utfRoot.resolve("settings.json"), new byte[]{(byte) 0xFF, (byte) 0xFE, (byte) 0x80});
        MapSettings recovered = new MapSettings(utfRoot);
        check(recovered.integer("radar.horizontalRange", null, "minecraft:overworld") == 256 && !recovered.isReadOnly(),
                "Malformed UTF-8 settings recovers from backup");

        ServerPolicy originalPolicy = new ServerPolicy();
        originalPolicy.version = 12;
        ServerPolicy.Rule r1 = rule("minimap.size", "limit", null);
        r1.min = 64; r1.max = 256; r1.allowed = new ArrayList<>(List.of(128, 192));
        originalPolicy.rules.add(r1);
        ServerPolicy clonedPolicy = originalPolicy.copy();
        check(originalPolicy.rules.equals(clonedPolicy.rules) && originalPolicy.rules.get(0).hashCode() == clonedPolicy.rules.get(0).hashCode(),
                "ServerPolicy.Rule implements value equality");
        clonedPolicy.rules.get(0).allowed.add(256);
        check(originalPolicy.rules.get(0).allowed.size() == 2 && !originalPolicy.rules.equals(clonedPolicy.rules),
                "ServerPolicy.copy creates an independent deep copy");

        Path atomicTarget = root.resolve("atomic-no-replace.txt");
        moe.liar.yangworldmap.core.AtomicFiles.writeAtomic(atomicTarget, "keep".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, false);
        boolean rejectedExisting = false;
        try {
            moe.liar.yangworldmap.core.AtomicFiles.writeAtomic(atomicTarget, "overwrite".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, false);
        } catch (java.nio.file.FileAlreadyExistsException expected) {
            rejectedExisting = true;
        }
        check(rejectedExisting && "keep".equals(Files.readString(atomicTarget)),
                "AtomicFiles.writeAtomic(..., false) refuses to overwrite an existing file and preserves its contents");
    }
}
