package moe.liar.yangworldmap.client.render;

import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.ui.UiLabels;
import moe.liar.yangworldmap.config.SettingKeys;
import moe.liar.yangworldmap.core.MapProjection;
import moe.liar.yangworldmap.core.Waypoint;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;

/** World-space waypoint labels with cross-dimension Overworld/Nether support and priority-ordered anti-overlap stacking. */
public final class WorldMarkers {
    /** Labels submitted in the last world-render event; these do not guarantee visible pixels. */
    private static final Identifier BEAM_TEXTURE = Identifier.withDefaultNamespace("textures/entity/beacon_beam.png");
    public static volatile int lastRenderedCount;
    public static volatile List<String> lastLabels = List.of();
    record MarkerEntry(Waypoint waypoint, double x, double z, boolean crossDimension, int order) {
        double distanceSquared(double cx, double cz) {
            double dx = x - cx, dz = z - cz;
            return dx * dx + dz * dz;
        }
    }
    private record FilterKey(long waypointRev, String dim, String instance, Waypoint target, boolean crossEnabled,
                             double crossFactor, String targetDim, double targetX, double targetZ) {}
    private record CameraKey(double x, double z, int distance, int limit) {}
    private static FilterKey cachedFilterKey;
    private static List<MarkerEntry> cachedEntries = List.of();
    private static CameraKey cachedCamera;
    private static List<MarkerEntry> cachedNearest = List.of();
    public static void clearCache() {
        cachedFilterKey = null; cachedEntries = List.of();
        cachedCamera = null; cachedNearest = List.of();
    }

    /** The target sorts first so distance culling can never hide it. Other entries are sorted by X. */
    static void index(List<MarkerEntry> entries, Waypoint target) {
        entries.sort(Comparator.<MarkerEntry>comparingInt(e -> e.waypoint == target ? 0 : 1)
                .thenComparingDouble(MarkerEntry::x));
    }

    static List<MarkerEntry> nearest(List<MarkerEntry> entries, Waypoint target, double x, double z, int distance, int limit) {
        List<MarkerEntry> points = new ArrayList<>(Math.min(entries.size(), limit));
        int lo = 0, hi = entries.size();
        while (lo < hi && entries.get(lo).waypoint == target) points.add(entries.get(lo++));
        int first = points.size();
        double range = distance == 0 ? Double.POSITIVE_INFINITY : distance;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (entries.get(mid).x - x < -range) lo = mid + 1;
            else hi = mid;
        }
        for (int i = lo; i < entries.size(); i++) {
            MarkerEntry e = entries.get(i);
            if (e.x - x > range) break;
            if (e.distanceSquared(x, z) <= range * range) points.add(e);
        }
        points.subList(first, points.size()).sort(Comparator.<MarkerEntry>comparingDouble(e -> e.distanceSquared(x, z))
                .thenComparingInt(MarkerEntry::order));
        return List.copyOf(points.subList(0, Math.min(limit, points.size())));
    }
    private WorldMarkers() {}
    public static void register(IEventBus bus) { bus.addListener(WorldMarkers::render); }
    private static void render(SubmitCustomGeometryEvent event) {
        lastRenderedCount=0;
        lastLabels=List.of();
        MapClient map=MapClient.get(); Minecraft mc=Minecraft.getInstance();
        if(map==null || mc.player==null || mc.gui.hud.isHidden() || map.instance()==null || map.dimension()==null) return;
        String dim=map.dimension(), instance=map.instance().id;
        if(!map.settings().bool("waypoint.enabled",instance,dim) || !map.settings().bool("waypoint.worldMarkers",instance,dim)) return;
        var camera=event.getLevelRenderState().cameraRenderState;
        if(!camera.initialized) return;
        int maxDistance=map.settings().integer("waypoint.maxDisplayDistance",instance,dim);
        boolean crossEnabled=map.settings().get(SettingKeys.WAYPOINT_CROSS_DIMENSION,instance,dim);
        String otherDim=MapProjection.counterpartDimension(dim);
        double crossFactor=crossEnabled && otherDim!=null?MapOverlayRenderer.scaleForDimension(map,otherDim)/MapOverlayRenderer.scaleForDimension(map,dim):1.0;
        Waypoint target=map.settings().bool("navigation.enabled",instance,dim)?map.navigation().target():null;
        FilterKey filterKey=new FilterKey(map.waypointRevision(),dim,instance,target,crossEnabled,crossFactor,
                target==null?null:target.dimension, target==null?0:target.x, target==null?0:target.z);
        List<MarkerEntry> entries;
        if(filterKey.equals(cachedFilterKey)) {
            entries=cachedEntries;
        } else {
            Set<String> disabledGroups=new HashSet<>();
            for(var g:map.groups()) if(!g.enabled) disabledGroups.add(g.name);
            var candidates=new ArrayList<>(map.waypoints());
            candidates.addAll(map.publicWaypoints());
            if(target!=null && !candidates.contains(target)) candidates.add(target);
            Set<String> linkedTargets=new HashSet<>();
            entries=new ArrayList<>();
            for(Waypoint w:candidates) {
                if((w.deletedAt!=0 && w!=target) || (!w.enabled && w!=target) || (!w.worldVisible && w!=target)) continue;
                if(w!=target && disabledGroups.contains(w.group)) continue;
                if(Objects.equals(dim,w.dimension)) {
                    entries.add(new MarkerEntry(w,w.x,w.z,false,entries.size()));
                    if(w.linkedPortalId!=null && !w.linkedPortalId.isBlank()) linkedTargets.add(w.linkedPortalId);
                }
            }
            if(crossEnabled && otherDim!=null) {
                for(Waypoint w:candidates) {
                    if((w.deletedAt!=0 && w!=target) || (!w.enabled && w!=target) || (!w.worldVisible && w!=target)) continue;
                    if(w!=target && disabledGroups.contains(w.group)) continue;
                    if(!Objects.equals(otherDim,w.dimension)) continue;
                    if(w.id!=null && linkedTargets.contains(w.id)) continue;
                    entries.add(new MarkerEntry(w,w.x*crossFactor,w.z*crossFactor,true,entries.size()));
                }
            }
            index(entries,target);
            cachedCamera=null;
            cachedNearest=List.of();
            cachedFilterKey=filterKey;
            cachedEntries=entries;
        }
        if(entries.isEmpty()) return;
        int maxMarkers=map.settings().integer("waypoint.maxWorldMarkers",instance,dim);
        CameraKey cameraKey=new CameraKey(camera.pos.x,camera.pos.z,maxDistance,maxMarkers);
        if(!cameraKey.equals(cachedCamera)) {
            cachedNearest=nearest(entries,target,camera.pos.x,camera.pos.z,maxDistance,maxMarkers);
            cachedCamera=cameraKey;
        }
        List<MarkerEntry> points=cachedNearest;
        if(points.isEmpty()) return;
        boolean showBeams=map.settings().bool("waypoint.beams",instance,dim);
        var forward=new org.joml.Vector3f(0,0,-1).rotate(camera.orientation);
        var camRight=new org.joml.Vector3f(1,0,0).rotate(camera.orientation);
        var camUp=new org.joml.Vector3f(0,1,0).rotate(camera.orientation);
        List<float[]> placedAngles=new ArrayList<>();
        float[] stackOffsets=new float[points.size()];
        double[] heights=new double[points.size()];
        double playerY=mc.player.getY();
        for(int i=0;i<points.size();i++) {
            MarkerEntry entry=points.get(i);
            Waypoint w=entry.waypoint;
            Integer terrainHeight=!entry.crossDimension && w.y==null?map.terrain().cachedHeight(dim,-1,(int)Math.floor(entry.x),(int)Math.floor(entry.z)):null;
            double height=entry.crossDimension?playerY:w.y!=null?w.y:terrainHeight!=null?terrainHeight:playerY;
            heights[i]=height;
            double dx=entry.x-camera.pos.x,dy=height-camera.pos.y,dz=entry.z-camera.pos.z;
            double distance=Math.sqrt(dx*dx+dy*dy+dz*dz);
            double dotFwd=distance>0?(dx*forward.x+dy*forward.y+dz*forward.z)/distance:-1;
            if(dotFwd<=0.2) continue;
            float yawOff=(float)((dx*camRight.x+dy*camRight.y+dz*camRight.z)/Math.max(1e-4,distance));
            float pitchOff=(float)((dx*camUp.x+dy*camUp.y+dz*camUp.z)/Math.max(1e-4,distance));
            float stack=0;
            for(int attempt=0;attempt<6;attempt++) {
                boolean collide=false;
                for(float[] prev:placedAngles) {
                    if(Math.abs(yawOff-prev[0])<0.09f && Math.abs((pitchOff+stack)-prev[1])<0.055f) {
                        collide=true;
                        break;
                    }
                }
                if(!collide) break;
                stack+=0.058f;
            }
            placedAngles.add(new float[]{yawOff,pitchOff+stack});
            stackOffsets[i]=stack;
        }
        var pose=event.getPoseStack();
        var collector=event.getSubmitNodeCollector();
        pose.pushPose();
        var labels=new ArrayList<String>(points.size());
        double clampDist=Math.min(128.0,Math.max(32.0,mc.options.getEffectiveRenderDistance()*12.0));
        double aimCos=Math.cos(Math.toRadians(map.settings().decimal("waypoint.nameAngleDegrees",instance,dim)));
        boolean showAllNames = MapKeys.isHeldInGame("names");
        float scroll=(float)((System.currentTimeMillis()%10000L)/10000.0);
        // Draw farthest markers first and target/closest last so higher-priority markers render on top.
        for(int i=points.size()-1;i>=0;i--) {
            MarkerEntry entry=points.get(i);
            Waypoint w=entry.waypoint;
            double height=heights[i];
            double dx=entry.x-camera.pos.x,dy=height-camera.pos.y,dz=entry.z-camera.pos.z;
            double distance=Math.sqrt(dx*dx+dy*dy+dz*dz);
            double rx=dx, ry=dy, rz=dz, renderDistance=distance;
            if(distance>clampDist && distance>1e-6) {
                double f=clampDist/distance; rx=dx*f; ry=dy*f; rz=dz*f; renderDistance=clampDist;
            }
            float scale=(float)(0.025*Math.max(0.6,Math.min(4.0,renderDistance/20.0)));
            double horizontal=Math.hypot(dx,dz);
            int baseAlpha=entry.crossDimension?190:255;
            int alpha=w==target || maxDistance==0?baseAlpha:(int)Math.max(0,Math.min(baseAlpha,baseAlpha*(maxDistance-horizontal)/Math.max(1,maxDistance*0.2)));
            if(alpha==0) continue;
            if(!entry.crossDimension && w.beam && showBeams && distance>1.5) {
                float distFade=(float)Math.min(1.0,Math.max(0.0,(distance-1.5)/4.0));
                int outerAlpha=(int)(Math.min(alpha,70)*distFade);
                int innerAlpha=(int)(Math.min(alpha,140)*distFade);
                if(outerAlpha>0) {
                    pose.pushPose(); pose.translate(dx,dy,dz);
                    int outerColor=(outerAlpha<<24)|(w.color&0xffffff);
                    int innerColor=(innerAlpha<<24)|0xffffff;
                    collector.submitCustomGeometry(pose, RenderTypes.beaconBeam(BEAM_TEXTURE, true), (poseEntry, beam) -> {
                        beamBox(poseEntry,beam,outerColor,0.28f,scroll);
                        beamBox(poseEntry,beam,innerColor,0.10f,scroll*1.6f);
                    });
                    pose.popPose();
                }
            }
            String vertical=entry.crossDimension?"":w.y==null?" ?":w.y>playerY+4?" ↑":w.y<playerY-4?" ↓":"";
            double dotFwd=distance>0?(dx*forward.x+dy*forward.y+dz*forward.z)/distance:-1;
            boolean aimed=dotFwd>=aimCos;
            String symbol=MapMarkerPrimitives.waypointBadgeSymbol(w);
            String dimTag=entry.crossDimension?" ["+UiLabels.dimension(w.dimension)+"]":"";
            String label=symbol+vertical+(w==target || aimed || showAllNames?" "+w.name+dimTag+"  "+Math.round(distance)+"m":"");
            if(stackOffsets[i]>0) {
                double lift=stackOffsets[i]*renderDistance;
                rx+=camUp.x*lift;
                ry+=camUp.y*lift;
                rz+=camUp.z*lift;
            }
            pose.pushPose(); pose.translate(rx,ry,rz); pose.rotate(camera.orientation); pose.scale(scale,-scale,scale);
            int bg=Math.min(alpha,160)<<24;
            int textRgb=entry.crossDimension?0xe0b8ff:(w.color&0xffffff);
            collector.submitText(pose,-mc.font.width(label)/2.0f,0,Component.literal(label).getVisualOrderText(),true,Font.DisplayMode.SEE_THROUGH,0xf000f0,(alpha<<24)|textRgb,bg,0);
            labels.add(label);
            pose.popPose();
        }
        pose.popPose();
        lastLabels=List.copyOf(labels);
        lastRenderedCount=labels.size();
    }
    private static void beamBox(PoseStack.Pose pose,VertexConsumer out,int color,float r,float vScroll) {
        beamQuad(pose,out,color,-r,-r,r,-r,vScroll);
        beamQuad(pose,out,color,r,-r,r,r,vScroll);
        beamQuad(pose,out,color,r,r,-r,r,vScroll);
        beamQuad(pose,out,color,-r,r,-r,-r,vScroll);
    }
    private static void beamQuad(PoseStack.Pose pose,VertexConsumer out,int color,float x1,float z1,float x2,float z2,float vScroll) {
        vertex(pose,out,color,x1,0,z1,0,vScroll); vertex(pose,out,color,x1,256,z1,0,vScroll+16);
        vertex(pose,out,color,x2,256,z2,1,vScroll+16); vertex(pose,out,color,x2,0,z2,1,vScroll);
    }
    private static void vertex(PoseStack.Pose pose,VertexConsumer out,int color,float x,float y,float z,float u,float v) {
        out.addVertex(pose,x,y,z).setColor(color).setUv(u,v).setOverlay(OverlayTexture.NO_OVERLAY).setLight(0xf000f0).setNormal(pose,0,1,0);
    }
}
