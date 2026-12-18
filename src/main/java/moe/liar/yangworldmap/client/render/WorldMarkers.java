package moe.liar.yangworldmap.client.render;

import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.core.Waypoint;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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

/** World-space waypoint labels. Register once on the NeoForge game event bus. */
public final class WorldMarkers {
    /** Labels submitted in the last world-render event; these do not guarantee visible pixels. */
    private static final Identifier BEAM_TEXTURE = Identifier.withDefaultNamespace("textures/entity/beacon_beam.png");
    public static volatile int lastRenderedCount;
    public static volatile List<String> lastLabels = List.of();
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
        Waypoint target=map.settings().bool("navigation.enabled",instance,dim)?map.navigation().target():null;
        var candidates=new ArrayList<>(map.waypoints());
        candidates.addAll(map.publicWaypoints());
        if(target!=null && !candidates.contains(target)) candidates.add(target);
        var points=candidates.stream().filter(w->(w.deletedAt==0 || w==target) && (w.enabled || w==target) && Objects.equals(dim,w.dimension) && (w.worldVisible || w==target))
                .filter(w->w==target || map.groups().stream().noneMatch(g->Objects.equals(g.name,w.group) && !g.enabled))
                .filter(w->w==target || maxDistance==0 || Math.hypot(w.x-camera.pos.x,w.z-camera.pos.z)<=maxDistance)
                .sorted(Comparator.<Waypoint>comparingInt(w->w==target?0:1).thenComparingDouble(w->Math.hypot(w.x-camera.pos.x,w.z-camera.pos.z)))
                .limit(map.settings().integer("waypoint.maxWorldMarkers",instance,dim))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        // Draw farthest markers first and the active target last so closer/target markers sit on top.
        points.sort(Comparator.<Waypoint>comparingInt(w->w==target?1:0).thenComparingDouble(w->-Math.hypot(w.x-camera.pos.x,w.z-camera.pos.z)));
        var pose=event.getPoseStack();
        var collector=event.getSubmitNodeCollector();
        pose.pushPose();
        var labels=new ArrayList<String>();
        var forward=new org.joml.Vector3f(0,0,-1).rotate(camera.orientation);
        double clampDist=Math.min(128.0,Math.max(32.0,mc.options.getEffectiveRenderDistance()*12.0));
        double aimCos=Math.cos(Math.toRadians(map.settings().decimal("waypoint.nameAngleDegrees",instance,dim)));
        boolean showAllNames = MapKeys.isHeld("names");
        for(Waypoint w:points) {
            Integer terrainHeight=w.y==null?map.terrain().cachedHeight(dim,-1,(int)Math.floor(w.x),(int)Math.floor(w.z)):null;
            double height=w.y!=null?w.y:terrainHeight!=null?terrainHeight:mc.player.getY();
            double dx=w.x-camera.pos.x,dy=height-camera.pos.y,dz=w.z-camera.pos.z;
            double distance=Math.sqrt(dx*dx+dy*dy+dz*dz);
            double rx=dx, ry=dy, rz=dz, renderDistance=distance;
            if(distance>clampDist && distance>1e-6) {
                double f=clampDist/distance; rx=dx*f; ry=dy*f; rz=dz*f; renderDistance=clampDist;
            }
            float scale=(float)(0.025*Math.max(0.6,Math.min(4.0,renderDistance/20.0)));
            double horizontal=Math.hypot(dx,dz);
            int alpha=w==target || maxDistance==0?255:(int)Math.max(0,Math.min(255,255*(maxDistance-horizontal)/Math.max(1,maxDistance*0.2)));
            if(alpha==0) continue;
            if(w.beam && map.settings().bool("waypoint.beams",instance,dim)) {
                pose.pushPose(); pose.translate(dx,dy,dz);
                int beamColor=(Math.min(alpha,80)<<24)|(w.color&0xffffff);
                collector.submitCustomGeometry(pose, RenderTypes.beaconBeam(BEAM_TEXTURE, true), (poseEntry, beam) -> {
                    beamQuad(poseEntry,beam,beamColor,-.25f,-.25f,.25f,-.25f);
                    beamQuad(poseEntry,beam,beamColor,.25f,-.25f,.25f,.25f);
                    beamQuad(poseEntry,beam,beamColor,.25f,.25f,-.25f,.25f);
                    beamQuad(poseEntry,beam,beamColor,-.25f,.25f,-.25f,-.25f);
                });
                pose.popPose();
            }
            String vertical=w.y==null?" ?":w.y>mc.player.getY()+4?" ↑":w.y<mc.player.getY()-4?" ↓":"";
            boolean aimed=distance>0 && (dx*forward.x+dy*forward.y+dz*forward.z)/distance>=aimCos;
            String symbol=(w.icon==null || w.icon.isBlank())?"◆":w.icon;
            String label=symbol+vertical+(w==target || aimed || showAllNames?" "+w.name+"  "+Math.round(distance)+"m":"");
            pose.pushPose(); pose.translate(rx,ry,rz); pose.rotate(camera.orientation); pose.scale(scale,-scale,scale);
            int bg=Math.min(alpha,150)<<24;
            collector.submitText(pose,-mc.font.width(label)/2.0f,0,Component.literal(label).getVisualOrderText(),true,Font.DisplayMode.SEE_THROUGH,0xf000f0,(alpha<<24)|(w.color&0xffffff),bg,0);
            labels.add(label);
            pose.popPose();
        }
        pose.popPose();
        lastLabels=List.copyOf(labels);
        lastRenderedCount=labels.size();
    }
    private static void beamQuad(PoseStack.Pose pose,VertexConsumer out,int color,float x1,float z1,float x2,float z2) {
        vertex(pose,out,color,x1,0,z1,0,0); vertex(pose,out,color,x1,256,z1,0,1);
        vertex(pose,out,color,x2,256,z2,1,1); vertex(pose,out,color,x2,0,z2,1,0);
    }
    private static void vertex(PoseStack.Pose pose,VertexConsumer out,int color,float x,float y,float z,float u,float v) {
        out.addVertex(pose,x,y,z).setColor(color).setUv(u,v).setOverlay(OverlayTexture.NO_OVERLAY).setLight(0xf000f0).setNormal(pose,0,1,0);
    }
}
