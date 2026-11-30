package moe.liar.yangworldmap.client.render;

import dev.fallacy.lib.ui.event.RegisterUiEvent;
import dev.fallacy.lib.ui.layout.LayoutKind;
import dev.fallacy.lib.ui.layout.PixelRect;
import dev.fallacy.lib.ui.render.ClipShape;
import dev.fallacy.lib.ui.render.UiRenderContext;
import dev.fallacy.lib.ui.widget.WidgetContext;
import dev.fallacy.lib.ui.widget.WidgetType;
import moe.liar.yangworldmap.client.MapClient;
import moe.liar.yangworldmap.client.MapKeys;
import moe.liar.yangworldmap.client.RadarContact;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.Route;
import moe.liar.yangworldmap.core.Waypoint;
import moe.liar.yangworldmap.terrain.MapColumn;
import moe.liar.yangworldmap.terrain.MapTile;
import moe.liar.yangworldmap.terrain.TerrainEngine;
import java.util.Objects;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** FallacyLib widget registration. Each widget obtains its mutable state from the binding context. */
public final class MapWidgets {
    private MapWidgets() {}
    public static void register(RegisterUiEvent event) {
        event.registerWidget(new Canvas());
        event.registerWidget(new Minimap());
        event.registerWidget(new Preview());
        event.registerWidget(new Info());
    }
    /** Releases the shared live minimap ring cache on disconnect. */
    public static void closeMinimapCache() { Minimap.closeSharedCache(); }
    /** Dispatches world-map shortcuts even when toolbar or sidebar widgets currently hold focus. */
    public static boolean handleCanvasKey(dev.fallacy.lib.ui.runtime.UiView view, KeyEvent e, MapViewState s) {
        MapClient m = MapClient.get();
        if (m == null || s == null || s.canvasBounds == null) return false;
        return Canvas.handleKey(view, s.canvasBounds, s.canvasMouseX, s.canvasMouseY, e, m, s);
    }
    private static MapViewState state(WidgetContext c) {
        MapViewState state=c.service(MapViewState.class);
        if(state!=null) return state;
        // FallacyLib's literal layout editor mounts custom widgets with an empty binding context.
        // Keep its state on the individual node instead of sharing a live map view.
        state=(MapViewState)c.state("map.view");
        if(state==null) { state=new MapViewState(); c.putState("map.view",state); }
        return state;
    }
    private static String dim(MapViewState s, MapClient m) { return s.dimension == null ? m.dimension() : s.dimension; }
    private static String instance(MapClient m) { return m.instance() == null ? null : m.instance().id; }
    private static boolean bool(MapClient m, String key, String d) { return m.settings().bool(key, instance(m), d); }
    private static int integer(MapClient m, String key, String d) { return m.settings().integer(key, instance(m), d); }
    private static String text(MapClient m, String key, String d) { return m.settings().text(key, instance(m), d); }
    private static boolean radarNames(MapClient m,String d,String category) {
        return bool(m,"radar.showNames",d) && (!"player".equals(category) || bool(m,"player.showNames",d));
    }
    private static Waypoint target(MapClient m,String d) { return bool(m,"navigation.enabled",d)?m.navigation().target():null; }
    private static TerrainEngine.ViewRequest viewRequest(MapClient m,MapViewState s,String d,boolean minimap) {
        String mode=minimap?"color":s.colorLayer;
        if(!minimap && "color".equals(mode)) mode=bool(m,"layers.height",d)?"height":bool(m,"layers.biome",d)?"biome":bool(m,"layers.light",d)?"light":"color";
        return new TerrainEngine.ViewRequest(text(m,"worldmap.colorMode",d),mode,bool(m,"worldmap.heightShading",d),!minimap && (s.unlitOverlay || bool(m,"layers.unlit",d)),!minimap && s.contours,!minimap && s.displayedLayer()<0);
    }
    private static final java.time.format.DateTimeFormatter RECORDED_TIME=java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault());
    private static double cx(PixelRect b) { return b.x() + b.width() / 2.0; }
    private static double cy(PixelRect b) { return b.y() + b.height() / 2.0; }
    private static int ir(double n) { return (int)Math.round(n); }
    /** Scale bar with a round 1/2/5 length that spans roughly 40-100 px. */
    private static void scaleBar(UiRenderContext r,int x,int y,double zoom) {
        if(!(zoom>0)) return; double target=80/zoom, pow=Math.pow(10,Math.floor(Math.log10(target))); double blocks=pow;
        for(double m:new double[]{1,2,5,10}) if(m*pow<=target) blocks=m*pow;
        int w=Math.max(1,(int)Math.round(blocks*zoom));
        String label=blocks>=1000?(blocks%1000==0?String.format(java.util.Locale.ROOT,"%.0f km",blocks/1000):String.format(java.util.Locale.ROOT,"%.1f km",blocks/1000)):blocks>=1?String.format(java.util.Locale.ROOT,"%.0f m",blocks):String.format(java.util.Locale.ROOT,"%.2f m",blocks);
        r.fill(x-1,y+9,w+2,5,0xa0000000);
        r.fill(x,y+10,w,3,0xffffffff); r.fill(x,y+10,w/2,3,0xff30343a); r.fill(x,y+10,1,3,0xffffffff);
        r.text(label,x,y,0xffffffff,true);
    }
    private static int floor(double n) { return (int)Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, Math.floor(n))); }
    private static int color(int c) { return (c & 0xff000000) == 0 ? c | 0xff000000 : c; }
    private static int withAlpha(int c, int alpha) { return (Math.max(0, Math.min(255, alpha)) << 24) | (c & 0xffffff); }
    /**
     * Waypoints to draw or hit-test in dimension {@code d}, navigation target first. The target is always shown;
     * other points must pass the view toggles, their own flags and group visibility.
     */
    private static List<Waypoint> shownPoints(MapClient m,MapViewState view,String d,boolean minimap) {
        if(!bool(m,"waypoint.enabled",d) || !bool(m,minimap?"waypoint.showOnMinimap":"waypoint.showOnMap",d)) return List.of();
        Waypoint target=target(m,d);
        List<Waypoint> shown=new ArrayList<>();
        if(target!=null && Objects.equals(target.dimension,d)) shown.add(target);
        if(!view.showWaypoints) return shown;
        Set<String> disabledGroups=new HashSet<>(); for(var g:m.groups()) if(!g.enabled) disabledGroups.add(g.name);
        for(List<Waypoint> source:List.of(m.waypoints(),m.publicWaypoints())) for(Waypoint w:source) {
            if(w==target || !Objects.equals(w.dimension,d) || !w.enabled || w.deletedAt!=0 || !(minimap?w.minimapVisible:w.globalVisible)) continue;
            if(!view.groupVisibility.getOrDefault(w.group,true) || disabledGroups.contains(w.group) || !view.showPublic && m.isPublicWaypoint(w)) continue;
            shown.add(w);
        }
        return shown;
    }
    private static void dot(UiRenderContext r, double x, double y, int size, int color) { r.fill(ir(x)-size/2, ir(y)-size/2, size, size, color(color)); }
    private static void waypointMarker(UiRenderContext r, Waypoint w, double x, double y, int size) { waypointMarker(r, w, x, y, size, 255); }
    private static void waypointMarker(UiRenderContext r, Waypoint w, double x, double y, int size, int alpha) {
        if (alpha <= 0) return;
        int c = withAlpha(w.color, alpha);
        if(w.icon==null || w.icon.isBlank()) r.fill(ir(x)-size/2, ir(y)-size/2, size, size, c);
        else r.text(w.icon,ir(x)-Minecraft.getInstance().font.width(w.icon)/2,ir(y)-4,c,true);
    }
    private static void radarMarker(UiRenderContext r, MapClient m, RadarContact contact, double x, double y, String dimension) { radarMarker(r, m, contact, x, y, dimension, 255); }
    private static void radarMarker(UiRenderContext r, MapClient m, RadarContact contact, double x, double y, String dimension, int hudAlpha) {
        if (hudAlpha <= 0) return;
        var position=m.currentPosition();
        double difference=position.y()==null?0:contact.y()-position.y();
        int elevAlpha=(int)Math.max(90,255-Math.min(165,Math.abs(difference)*3));
        int alpha=Math.max(1, (int)Math.round(elevAlpha * (hudAlpha / 255.0)));
        int markerColor=(alpha<<24)|(contact.color()&0xffffff);
        boolean avatar=false;
        if (bool(m,"radar.showAvatars",dimension) && contact.category().equals("player") && Minecraft.getInstance().level!=null) {
            for(var player:Minecraft.getInstance().level.players()) if(player.getUUID().toString().equals(contact.id())) {
                try { var texture=player.getSkin().body().texturePath(); var rect=new PixelRect(ir(x)-4,ir(y)-4,8,8);
                    r.textureTinted(texture,rect,8f/64,8f/64,16f/64,16f/64,(alpha<<24)|0xffffff);
                    r.textureTinted(texture,rect,40f/64,8f/64,48f/64,16f/64,(alpha<<24)|0xffffff); avatar=true;
                } catch(RuntimeException ignored) { }
                break;
            }
        }
        if(!avatar) {
            if(difference>4) { line(r,x,y-4,x-4,y+3,markerColor); line(r,x,y-4,x+4,y+3,markerColor); line(r,x-4,y+3,x+4,y+3,markerColor); }
            else if(difference< -4) { line(r,x,y+4,x-4,y-3,markerColor); line(r,x,y+4,x+4,y-3,markerColor); line(r,x-4,y-3,x+4,y-3,markerColor); }
            else r.fill(ir(x)-(contact.category().equals("player")?2:2), ir(y)-(contact.category().equals("player")?2:2), contact.category().equals("player")?5:4, contact.category().equals("player")?5:4, markerColor);
        }
        if(bool(m,"radar.showHeightDifference",dimension) && position.y()!=null && Math.abs(contact.y()-position.y())>4)
            r.text(contact.y()>position.y()?"↑":"↓",ir(x)+3,ir(y)-6,markerColor,true);
    }
    private static void playerArrow(UiRenderContext r,double x,double y,double yaw) { playerArrow(r, x, y, yaw, 255); }
    private static void playerArrow(UiRenderContext r,double x,double y,double yaw,int alpha) {
        if (alpha <= 0) return;
        double a=Math.toRadians(yaw),dx=-Math.sin(a),dz=Math.cos(a);
        int shadow=withAlpha(0x0b0d10, Math.min(255, alpha));
        int fill=withAlpha(0xffffff, alpha);
        line(r,x+dx*6,y+dz*6+1,x-dx*4-dz*3,y-dz*4+dx*3+1,shadow);
        line(r,x+dx*6,y+dz*6+1,x-dx*4+dz*3,y-dz*4-dx*3+1,shadow);
        line(r,x+dx*6,y+dz*6,x-dx*4-dz*3,y-dz*4+dx*3,fill);
        line(r,x+dx*6,y+dz*6,x-dx*4+dz*3,y-dz*4-dx*3,fill);
    }
    private static void line(UiRenderContext r, double x1, double y1, double x2, double y2, int color) {
        PixelRect clip=r.clip(); double dx=x2-x1,dy=y2-y1; double[] range={0,1};
        if(!clipLine(-dx,x1-clip.x(),range) || !clipLine(dx,clip.right()-1-x1,range)
                || !clipLine(-dy,y1-clip.y(),range) || !clipLine(dy,clip.bottom()-1-y1,range)) return;
        x2=x1+dx*range[1]; y2=y1+dy*range[1]; x1+=dx*range[0]; y1+=dy*range[0];
        int n = Math.min(4096, (int)Math.ceil(Math.max(Math.abs(x2-x1), Math.abs(y2-y1))));
        if (n == 0) { dot(r,x1,y1,1,color); return; }
        for (int i=0;i<=n;i++) dot(r,x1+(x2-x1)*i/n,y1+(y2-y1)*i/n,1,color);
    }
    private static boolean clipLine(double p,double q,double[] t) {
        if(p==0) return q>=0;
        double v=q/p; if(p<0) {if(v>t[1])return false;t[0]=Math.max(t[0],v);}
        else {if(v<t[0])return false;t[1]=Math.min(t[1],v);} return true;
    }
    private static final class FlatPins implements AutoCloseable {
        private TerrainEngine terrain;
        private List<MapTile> tiles=List.of();
        void nextFrame() {
            if(terrain!=null) terrain.unpinTiles(tiles);
            tiles=List.of();
        }
        void hold(TerrainEngine owner,List<MapTile> value) {
            owner.pinTiles(value);
            terrain=owner; tiles=value;
        }
        void touch(TerrainEngine owner,String dim,int layer,int x0,int z0,int x1,int z1) { terrain=owner; owner.touchRenderRegions(this,dim,layer,x0,z0,x1,z1); }
        public void close() { if(terrain!=null) { terrain.unpinTiles(tiles); terrain.releaseRenderRegions(this); } terrain=null; tiles=List.of(); }
    }
    private static void tiles(UiRenderContext r, PixelRect b, MapClient m, MapViewState s, String dimension, double x, double z, double zoom, int layer, FlatPins pins) {
        int minX=floor(x-b.width()/2.0/zoom), minZ=floor(z-b.height()/2.0/zoom), maxX=floor(x+b.width()/2.0/zoom), maxZ=floor(z+b.height()/2.0/zoom);
        pins.nextFrame();
        pins.touch(m.terrain(),dimension,layer,minX,minZ,maxX,maxZ);
        List<MapTile> tiles=m.terrain().tiles(dimension,minX,minZ,maxX,maxZ,zoom,layer,viewRequest(m,s,dimension,false));
        pins.hold(m.terrain(),tiles);
        if(layer<0) UnexploredMapBackground.render(r,b,s);
        else r.fill(b,0xff22252a);
        drawTiles(r,b,tiles,x,z,zoom);
    }
    private static void drawTiles(UiRenderContext r, PixelRect b, List<MapTile> tiles, double x, double z, double zoom) {
        for (MapTile t : tiles) {
            int left=ir(cx(b)+(t.x()-x)*zoom), top=ir(cy(b)+(t.z()-z)*zoom);
            int right=ir(cx(b)+(t.x()+(double)t.size()-x)*zoom);
            int bottom=ir(cy(b)+(t.z()+(double)t.size()-z)*zoom);
            float u0=(float)((t.x()-(double)t.sourceX())/t.sourceSize()), v0=(float)((t.z()-(double)t.sourceZ())/t.sourceSize());
            float u1=(float)((t.x()+(double)t.size()-t.sourceX())/t.sourceSize()), v1=(float)((t.z()+(double)t.size()-t.sourceZ())/t.sourceSize());
            r.texture(t.texture(),new PixelRect(left,top,right-left,bottom-top),u0,v0,u1,v1);
        }
    }
    private static void grid(UiRenderContext r, PixelRect b, MapViewState s, int spacing, int color) {
        if (spacing*s.zoom < 5) return;
        double left=s.centerX-b.width()/2.0/s.zoom, right=s.centerX+b.width()/2.0/s.zoom;
        double top=s.centerZ-b.height()/2.0/s.zoom, bottom=s.centerZ+b.height()/2.0/s.zoom;
        for (double x=Math.ceil(left/spacing)*spacing;x<=right;x+=spacing) r.fill(ir(cx(b)+(x-s.centerX)*s.zoom),b.y(),1,b.height(),color);
        for (double z=Math.ceil(top/spacing)*spacing;z<=bottom;z+=spacing) r.fill(b.x(),ir(cy(b)+(z-s.centerZ)*s.zoom),b.width(),1,color);
    }
    private static double[] rotate(double x, double z, int orientation) {
        return switch(Math.floorMod(orientation,4)) { case 1 -> new double[]{-z,x}; case 2 -> new double[]{-x,-z}; case 3 -> new double[]{z,-x}; default -> new double[]{x,z}; };
    }
    private static double[] unrotate(double x,double z,int orientation) { return rotate(x,z,-orientation); }
    /** Intersection with the projection's reference plane, used only as a zoom anchor. */
    static double[] isometricZoomFallback(MapViewState s,double dx,double dy) {
        double horizontal=dx/(2*s.zoom), vertical=dy/s.zoom;
        double[] offset=unrotate((vertical+horizontal)/2,(vertical-horizontal)/2,s.orientation);
        return new double[]{s.centerX+offset[0],s.centerZ+offset[1]};
    }
    static double[] project(PixelRect b, MapViewState s, double x, double z, double h) {
        return project(b,s,x,z,h,s.orientation);
    }
    static double[] project(PixelRect b, MapViewState s, double x, double z, double h, int orientation) {
        double[] p=rotate(x-s.centerX,z-s.centerZ,orientation);
        return new double[]{cx(b)+(p[0]-p[1])*2*s.zoom,cy(b)+(p[0]+p[1]-(h-64)*2*s.heightScale)*s.zoom};
    }
    static double[] point(PixelRect b, MapViewState s, double x, double z, Double y) {
        return s.isometric ? project(b,s,x,z,y==null?64:y) : new double[]{cx(b)+(x-s.centerX)*s.zoom,cy(b)+(z-s.centerZ)*s.zoom};
    }
    private static Waypoint waypointAt(WidgetContext c,MapClient m,MapViewState s,double x,double y) {
        return waypointAt(c.bounds(), m, s, x, y);
    }
    private static Waypoint waypointAt(PixelRect bounds, MapClient m, MapViewState s, double x, double y) {
        String d=dim(s,m);
        if(!bool(m,"waypoint.enabled",d) || !bool(m,"waypoint.showOnMap",d)) return null;
        Waypoint best=null; double bestDist=8.0001;
        for(Waypoint w:shownPoints(m,s,d,false)) {
            double[] p=point(bounds,s,w.x,w.z,w.y);
            double dist=Math.hypot(x-p[0],y-p[1]);
            if(dist<=bestDist) { bestDist=dist; best=w; }
        }
        return best;
    }
    private static RadarContact radarAt(WidgetContext c,MapClient m,MapViewState s,double x,double y) {
        if(!s.showRadar || !Objects.equals(dim(s,m),m.dimension())) return null;
        RadarContact best=null; double bestDist=7.0001;
        for(RadarContact contact:m.radar(c.delta())) {
            double[] p=point(c.bounds(),s,contact.x(),contact.z(),contact.y());
            double dist=Math.hypot(x-p[0],y-p[1]);
            if(dist<=bestDist) { bestDist=dist; best=contact; }
        }
        return best;
    }
    private static void drawMapLabel(UiRenderContext r, PixelRect bounds, double px, double py, String text, int color) {
        int width=r.textWidth(text), height=r.fontHeight();
        int lx=ir(px)+5, ly=ir(py)-4;
        if(lx+width+4>bounds.right()-2) lx=Math.max(bounds.x()+2, ir(px)-5-width);
        ly=Math.max(bounds.y()+2, Math.min(bounds.bottom()-height-2, ly));
        r.fill(lx-2,ly-1,width+4,height+2,0x90101318);
        r.text(text,lx,ly,color,true);
    }
    private static void overlays(WidgetContext c, MapClient m, MapViewState s, String d) {
        PixelRect b=c.bounds(); UiRenderContext r=c.render(); List<PixelRect> labels=new ArrayList<>();
        if (!s.isometric) {
            if(s.chunkGrid || bool(m,"worldmap.chunkGrid",d)) grid(r,b,s,16,0x66555555);
            if(s.regionGrid || bool(m,"worldmap.regionGrid",d)) grid(r,b,s,512,0x99ffffff);
            if(Objects.equals(d,m.dimension()) && Minecraft.getInstance().level!=null) {
                var border=Minecraft.getInstance().level.getWorldBorder();
                double left=cx(b)+(border.getMinX()-s.centerX)*s.zoom, right=cx(b)+(border.getMaxX()-s.centerX)*s.zoom;
                double top=cy(b)+(border.getMinZ()-s.centerZ)*s.zoom, bottom=cy(b)+(border.getMaxZ()-s.centerZ)*s.zoom;
                if(left>=b.x() && left<b.right()) r.fill(ir(left),b.y(),1,b.height(),0xffff6666);
                if(right>=b.x() && right<b.right()) r.fill(ir(right),b.y(),1,b.height(),0xffff6666);
                if(top>=b.y() && top<b.bottom()) r.fill(b.x(),ir(top),b.width(),1,0xffff6666);
                if(bottom>=b.y() && bottom<b.bottom()) r.fill(b.x(),ir(bottom),b.width(),1,0xffff6666);
            }
            List<Route> routes=new ArrayList<>(m.routes()); routes.addAll(s.routes);
            if(s.showRoutes && bool(m,"navigation.routes",d)) for(Route route:routes) for(int i=1;i<route.points.size();i++) {
                Waypoint a=route.points.get(i-1), p=route.points.get(i);
                if(Objects.equals(a.dimension,d)&&Objects.equals(p.dimension,d)) { double[] aa=point(b,s,a.x,a.z,a.y), pp=point(b,s,p.x,p.z,p.y); line(r,aa[0],aa[1],pp[0],pp[1],0xfff0c050); }
            }
            if(s.showTrack && bool(m,"navigation.track",d)) for(var segment:m.track().segments) for(int i=1;i<segment.size();i++) {
                var a=segment.get(i-1); var p=segment.get(i);
                if(Objects.equals(a.dimension(),d) && Objects.equals(p.dimension(),d)) {
                    double[] aa=point(b,s,a.x(),a.z(),a.y()),pp=point(b,s,p.x(),p.z(),p.y()); line(r,aa[0],aa[1],pp[0],pp[1],0xff65c4ed);
                }
            }
            if(s.showClaims) for(var claim:m.claims()) if(Objects.equals(claim.dimension(),d)) {
                double[] a=point(b,s,claim.minX(),claim.minZ(),null),p=point(b,s,claim.maxX(),claim.maxZ(),null);
                line(r,a[0],a[1],p[0],a[1],claim.color()); line(r,p[0],a[1],p[0],p[1],claim.color());
                line(r,p[0],p[1],a[0],p[1],claim.color()); line(r,a[0],p[1],a[0],a[1],claim.color());
            }
        }
        Waypoint target=target(m,d);
        for(Waypoint w:shownPoints(m,s,d,false)) {
            double[] p=point(b,s,w.x,w.z,w.y); if(!b.contains(p[0],p[1])) continue;
            boolean selected=s.selectedWaypoint!=null && Objects.equals(w.id,s.selectedWaypoint.id);
            boolean hovered=Objects.equals(w.id,s.hoveredWaypointId);
            if(selected || hovered) { r.outline(new PixelRect(ir(p[0])-8,ir(p[1])-8,17,17),1,selected?0xffffd45a:0xff70dfff); }
            waypointMarker(r,w,p[0],p[1],w==target?7:5);
            if(selected || hovered || w==target || MapKeys.isHeld("names") || bool(m,"waypoint.showAllNames",d) || Math.hypot(c.mouseX()-p[0],c.mouseY()-p[1])<8) {
                String label=w.name; int width=Minecraft.getInstance().font.width(label);
                if(width>120) { while(label.length()>1 && Minecraft.getInstance().font.width(label+"…")>120) label=label.substring(0,label.length()-1); label+="…"; width=Minecraft.getInstance().font.width(label); }
                int lx=ir(p[0])+5,ly=ir(p[1])-4;
                if(lx+width+4>b.right()-2) lx=Math.max(b.x()+2, ir(p[0])-5-width);
                ly=Math.max(b.y()+2, Math.min(b.bottom()-r.fontHeight()-2, ly));
                PixelRect box=new PixelRect(lx-2,ly-1,width+4,r.fontHeight()+2);
                boolean collision=false; for(PixelRect other:labels) if(box.x()<other.right() && box.right()>other.x() && box.y()<other.bottom() && box.bottom()>other.y()) {collision=true;break;}
                if(!collision || w==target || selected || hovered) { labels.add(box); r.fill(box,0x90101318); r.text(label,lx,ly,0xffffffff,true); }
            }
        }
        if(Objects.equals(d,m.dimension())) {
            if(s.showRadar) for(RadarContact contact:m.radar(c.delta())) { double[] p=point(b,s,contact.x(),contact.z(),contact.y()); if(b.contains(p[0],p[1])) { radarMarker(r,m,contact,p[0],p[1],d); if(Math.hypot(c.mouseX()-p[0],c.mouseY()-p[1])<7) {var player=m.currentPosition(); String label=(radarNames(m,d,contact.category())?contact.name()+"  ":"")+contact.type(); if(player!=null) label+="  "+Math.round(Math.hypot(contact.x()-player.x(),contact.z()-player.z()))+"m"+(player.y()==null?"":String.format(java.util.Locale.ROOT,"  %+.0f",contact.y()-player.y())); drawMapLabel(r,b,p[0],p[1],label,0xffffffff); } } }
            if(s.showTeam && bool(m,"player.teamPositions",d)) for(var contact:m.teamPositions()) if(Objects.equals(d,contact.dimension()) && contact.expiresAt()>System.currentTimeMillis()) {double[] p=point(b,s,contact.x(),contact.z(),contact.y());if(b.contains(p[0],p[1])) {dot(r,p[0],p[1],5,0xff70d0ff);if(radarNames(m,d,"player")) drawMapLabel(r,b,p[0],p[1],contact.name(),0xffffffff);}}
            Coordinates.Position pos=m.currentPosition(); if(pos!=null && bool(m,"worldmap.showPlayer",d)) { double[] p=point(b,s,pos.x(),pos.z(),pos.y()); double yaw=Minecraft.getInstance().player==null?0:Minecraft.getInstance().player.getViewYRot(c.delta()); if(s.isometric) { double a=Math.toRadians(yaw); double[] v=rotate(-Math.sin(a),Math.cos(a),s.orientation); double dx=2*(v[0]-v[1]),dy=v[0]+v[1]; yaw=Math.toDegrees(Math.atan2(-dx,dy)); } playerArrow(r,p[0],p[1],yaw); }
        }
    }
    private static double[] pick(WidgetContext c, MapClient m, MapViewState s, double x, double y) {
        PixelRect b=c.bounds();
        if(!s.isometric) return new double[]{s.centerX+(x-cx(b))/s.zoom,s.centerZ+(y-cy(b))/s.zoom};
        // Trace the screen ray through the recorded vertical extent, testing top and visible faces.
        double dx=(x-cx(b))/(2*s.zoom), dy=(y-cy(b))/s.zoom;
        int[] bounds=m.terrain().recordedHeightBounds(dim(s,m),-1);
        if(bounds==null) return null;
        double bestDepth=Double.NEGATIVE_INFINITY; double[] best=null;
        for(int h=bounds[0]-128;h<=bounds[1];h++) {
            double sum=dy+(h-64)*2*s.heightScale;
            double[] v=unrotate((sum+dx)/2,(sum-dx)/2,s.orientation);
            int baseX=floor(s.centerX+v[0]), baseZ=floor(s.centerZ+v[1]);
            for(int ox=-1;ox<=1;ox++) for(int oz=-1;oz<=1;oz++) {
            int wx=baseX+ox,wz=baseZ+oz;
            MapColumn col=m.terrain().column(dim(s,m),-1,wx,wz);
            if(col!=null) {
                double[] top=project(b,s,wx,wz,col.height());
                double vertical=y-top[1], horizontal=x-top[0], half=2*s.zoom;
                boolean hit=Math.abs(horizontal)/half+Math.abs(vertical)/s.zoom<=1;
                double[] side=rotate(horizontal>=0?1:0,horizontal>=0?0:1,-s.orientation);
                MapColumn neighbor=m.terrain().column(dim(s,m),-1,wx+(int)side[0],wz+(int)side[1]);
                int depth=Math.max(0,Math.min(neighbor==null?4:128,col.height()-(neighbor==null?col.height()-4:neighbor.height())));
                hit |= Math.abs(horizontal)<=half && vertical>=0 && vertical<=depth*2*s.heightScale*s.zoom;
                double[] rotated=rotate(wx-s.centerX,wz-s.centerZ,s.orientation);
                double order=rotated[0]+rotated[1];
                if(hit && order>bestDepth) {bestDepth=order;best=new double[]{wx,wz,col.height()-Math.max(0,Math.min(depth,Math.floor(vertical/(2*s.heightScale*s.zoom))))};}
            }
            }
        }
        return best;
    }
    private static final class Canvas implements WidgetType {
        private record Press(double x, double y, double lastX, double lastY, boolean doubleClick, boolean dragged) {}
        public String id(){return "yangworldmap:map_canvas";} public LayoutKind layoutKind(){return LayoutKind.LEAF;} public boolean focusable(){return true;}
        private static void clearCursor(MapViewState s,String dimension,String status) {
            s.cursorX=null; s.cursorY=null; s.cursorZ=null; s.cursorDimension=dimension; s.cursorStatus=status;
        }
        private static void updateCursor(WidgetContext c,MapClient m,MapViewState s,String dimension,double x,double y) {
            if(!c.bounds().contains(x,y)) {clearCursor(s,dimension,"outside");return;}
            double[] p=pick(c,m,s,x,y);
            if(p==null) {clearCursor(s,dimension,"unknown");return;}
            s.cursorX=p[0];s.cursorZ=p[1];s.cursorDimension=dimension;
            MapColumn column=m.terrain().column(dimension,s.displayedLayer(),floor(p[0]),floor(p[1]));
            s.cursorY=column==null?null:p.length>2?p[2]:(double)column.height();
            if(column!=null) s.cursorStatus="recorded";
            else s.cursorStatus=m.terrain().regionState(dimension,s.displayedLayer(),Math.floorDiv(floor(p[0]),512),Math.floorDiv(floor(p[1]),512)).name().toLowerCase(java.util.Locale.ROOT);
        }
        private record MenuContext(MapClient client, TerrainEngine terrain, Object level, int generation,
                                   String instance, String dimension, int layer, String mode, boolean isometric,
                                   double x, Double y, double z, Waypoint waypoint, boolean personal) { }
        private static int connectionGeneration() {
            var connection=Minecraft.getInstance().getConnection();
            return connection instanceof moe.liar.yangworldmap.client.identity.SpawnAccess access ? access.yangworldmap$generation() : -1;
        }
        private static boolean validMenu(WidgetContext c, MapViewState s, MapClient m, Object session) {
            if (!s.ownsContextMenu(session)) return false;
            if (!(c.state("map.menuContext") instanceof MenuContext menu) || m==null || !m.active() || m.terrain()==null
                    || menu.client()!=m || menu.terrain()!=m.terrain() || menu.level()!=Minecraft.getInstance().level
                    || menu.generation()!=connectionGeneration() || !Objects.equals(menu.instance(),m.instanceId())
                    || !Objects.equals(menu.dimension(),dim(s,m)) || menu.layer()!=s.layer
                    || !Objects.equals(menu.mode(),s.mode) || menu.isometric()!=s.isometric
                    || !bool(m,"worldmap.enabled",menu.dimension())
                    || s.disabledLayerKey(m,menu.dimension(),s.displayedLayer())!=null
                    || ("auto".equals(s.mode) && Objects.equals(menu.dimension(),m.dimension())
                        && menu.layer()!=(m.caveMode()?m.layer():-1))) {
                s.closeContextMenu(); return false;
            }
            return true;
        }
        public void unmounted(WidgetContext c) { if(state(c).ownsContextMenu(c.state("map.menuSession"))) state(c).closeContextMenu(); if(c.state("map.isoCache") instanceof IsometricCache cache) cache.close(); c.putState("map.isoCache",null); if(c.state("map.flatPins") instanceof FlatPins pins) pins.close(); c.putState("map.flatPins",null); clearCursor(state(c),null,"outside"); }
        private static final int MENU_ROW=14, MENU_HEADER=14;
        private static String[] menuActions(WidgetContext c) {
            MenuContext target=(MenuContext)c.state("map.menuContext");
            MapClient m=target==null?MapClient.get():target.client();
            boolean hasTarget=m!=null && target!=null && target(m, target.dimension())!=null;
            List<String> list=new ArrayList<>();
            if(target!=null && target.waypoint()!=null) {
                if(target.personal()) {
                    list.add("edit"); list.add("navigate");
                    if(m!=null && m.canTeleport(target.waypoint())) list.add("teleport");
                    if(hasTarget) list.add("cancel_navigation");
                    list.add("hide"); list.add("delete"); list.add("share");
                } else {
                    list.add("navigate");
                    if(m!=null && m.canTeleport(target.waypoint())) list.add("teleport");
                    if(hasTarget) list.add("cancel_navigation");
                    list.add("share");
                }
            } else {
                list.add("create"); list.add("navigate");
                if(hasTarget) list.add("cancel_navigation");
                list.add("copy_coordinates"); list.add("share"); list.add("retry_region");
                list.add(Boolean.TRUE.equals(c.state("map.confirmRebuild"))?"confirm_rebuild_region":"rebuild_region");
            }
            return list.toArray(String[]::new);
        }
        private void openMenu(WidgetContext c,MapViewState s,double x,double y) {
            int rows=menuActions(c).length;
            var point=c.screenPoint(x,y);
            Object session=new Object();
            c.putState("map.menuSession",session);
            s.openContextMenu(session, () -> c.view().popups().close());
            c.view().popups().open(new PixelRect(ir(point.x()),ir(point.y()),1,1),new dev.fallacy.lib.ui.runtime.PopupLayer.PopupContent() {
                private double mouseX=Double.NaN,mouseY=Double.NaN;
                public int measureWidth(net.minecraft.client.gui.Font font,int cellSize) { return 156; }
                public int measureHeight(net.minecraft.client.gui.Font font,int cellSize) { return MENU_HEADER+rows*MENU_ROW+2; }
                public void render(UiRenderContext r,PixelRect menu) {
                    if(!validMenu(c,s,MapClient.get(),session)) return;
                    r.fill(menu.x()+2,menu.y()+2,menu.width(),menu.height(),0x60000000); r.fill(menu,0xf01b1e23); r.outline(menu,1,0xff3c424c);
                    MenuContext target=(MenuContext)c.state("map.menuContext");
                    boolean hideCoords=target.client()!=null && bool(target.client(),"privacy.hideCoordinates",target.dimension());
                    String header=target.waypoint()!=null ? target.waypoint().name : hideCoords ? Component.translatable("yangworldmap.ui.map_location").getString()
                            : String.format(java.util.Locale.ROOT,"%d %s %d",floor(target.x()),target.y()==null?"?":Integer.toString(floor(target.y())),floor(target.z()));
                    r.text(r.ellipsize(header,menu.width()-10),menu.x()+5,menu.y()+4,0xff9aa3ae,false);
                    r.fill(menu.x()+1,menu.y()+MENU_HEADER-1,menu.width()-2,1,0xff3c424c);
                    String[] actions=menuActions(c);
                    for(int i=0;i<actions.length;i++) {
                        int y=menu.y()+MENU_HEADER+i*MENU_ROW; PixelRect row=new PixelRect(menu.x()+1,y,menu.width()-2,MENU_ROW);
                        if(row.contains(mouseX,mouseY)) r.fill(row,0x40f2b33d);
                        boolean danger=actions[i].equals("delete") || actions[i].equals("confirm_rebuild_region");
                        r.text(Component.translatable("yangworldmap.ui."+actions[i]),menu.x()+6,y+3,danger?0xffff7070:0xffe9edf5,false);
                    }
                }
                public boolean mouseMoved(double x,double y,PixelRect bounds) { mouseX=x; mouseY=y; return true; }
                public boolean mousePressed(MouseButtonEvent e,PixelRect bounds) {
                    MapClient m=MapClient.get(); if(!validMenu(c,s,m,session)) return true;
                    if(e.button()==0) {
                        if (!menuClick(c,m,s,bounds,e.x(),e.y()) && s.ownsContextMenu(session)) s.closeContextMenu();
                    } else if(e.button()==1 && !bounds.contains(e.x(),e.y())) {
                        s.closeContextMenu();
                        Canvas.this.mousePressed(c,e,false);
                    }
                    return true;
                }
                public void closed() { s.contextMenuClosed(session); }
            });
        }
        public void render(WidgetContext c) {
            if(c.state("map.flatPins") instanceof FlatPins pins) pins.close();
            MapClient m=MapClient.get(); if(m==null || m.terrain()==null) return;
            MapViewState s=state(c);
            s.canvasBounds=c.bounds(); s.canvasMouseX=c.mouseX(); s.canvasMouseY=c.mouseY();
            if(!m.active()) { if(c.state("map.isoCache") instanceof IsometricCache cache) { cache.close(); c.putState("map.isoCache",null); } c.render().fill(c.bounds(),0xff22252a); c.render().text(m.recordingStatus(),c.bounds().x()+5,c.bounds().y()+5,0xffffffff,true); return; }
            Coordinates.Position pos=m.currentPosition();
            if(s.following && pos!=null && pos.dimension()!=null && !Objects.equals(dim(s,m),pos.dimension())) { s.setDimension(pos.dimension()); s.follow(); }
            String d=dim(s,m); if(d==null) return;
            var enabled=m.settings().effective("worldmap.enabled",instance(m),d);
            if(!Boolean.TRUE.equals(enabled.value())) {
                if(c.state("map.isoCache") instanceof IsometricCache cache) { cache.close(); c.putState("map.isoCache",null); }
                clearCursor(s,d,"disabled");
                PixelRect b=c.bounds(); var r=c.render(); r.fill(b,0xff22252a);
                boolean server=enabled.source()!=null && enabled.source().startsWith("server_");
                s.hover=""; s.status=Component.translatable(server?"yangworldmap.ui.map_disabled_server":"yangworldmap.ui.map_disabled").getString();
                r.text(s.status,b.x()+8,b.y()+8,0xffffffff,true);
                if(enabled.reason()!=null && !enabled.reason().isBlank()) r.text(enabled.reason(),b.x()+8,b.y()+20,0xffffffff,true);
                return;
            }
            s.synchronize(); s.setIsometric(s.isometric); s.advanceZoom();
            String disabledKey=s.disabledLayerKey(m,d,s.displayedLayer());
            if(disabledKey!=null) {
                if(c.state("map.isoCache") instanceof IsometricCache cache) { cache.close(); c.putState("map.isoCache",null); }
                s.closeContextMenu();
                var rule=m.settings().effective(disabledKey,instance(m),d);
                clearCursor(s,d,"disabled");
                s.hover=""; s.status=Component.translatable("yangworldmap.ui.disabled").getString()+(rule.reason()==null || rule.reason().isBlank()?"":" · "+rule.reason());
                c.render().fill(c.bounds(),0xff22252a); c.render().text(s.status,c.bounds().x()+5,c.bounds().y()+5,0xffffffff,true); return;
            }
            s.setHeightScale(m.settings().decimal("worldmap.isometric.heightScale",instance(m),d));
            if(s.following && pos!=null && Objects.equals(d,pos.dimension())) s.followPosition(pos.x(),pos.y(),pos.z());
            PixelRect b=c.bounds(); UiRenderContext r=c.render(); r.pushClip(b);
            long now=System.nanoTime(); Object last=c.state("map.cursorSample");
            if(!b.contains(c.mouseX(),c.mouseY())) clearCursor(s,d,"outside");
            else if(!s.isometric || !Objects.equals(s.cursorDimension,d) || !(last instanceof Long time) || now-time>=250_000_000L) {
                updateCursor(c,m,s,d,c.mouseX(),c.mouseY()); c.putState("map.cursorSample",now);
            }
            if(s.isometric) {
                if(c.state("map.flatPins") instanceof FlatPins pins) {pins.close();c.putState("map.flatPins",null);}
                IsometricCache cache=(IsometricCache)c.state("map.isoCache");
                if(cache==null) {cache=new IsometricCache();c.putState("map.isoCache",cache);}
                cache.render(r,b,m.terrain(),instance(m),d,s,viewRequest(m,s,d,false));
            } else {
                if(c.state("map.isoCache") instanceof IsometricCache cache) {cache.close();c.putState("map.isoCache",null);}
                FlatPins pins=(FlatPins)c.state("map.flatPins");
                if(pins==null) {pins=new FlatPins();c.putState("map.flatPins",pins);}
                tiles(r,b,m,s,d,s.centerX,s.centerZ,s.zoom,s.displayedLayer(),pins);
            }
            overlays(c,m,s,d);
            int compassX=b.right()-24,compassY=b.y()+52; double[] north=s.isometric?rotate(0,-1,s.orientation):new double[]{0,-1};
            double vx=s.isometric?(north[0]-north[1])*2:north[0], vy=s.isometric?north[0]+north[1]:north[1], norm=Math.hypot(vx,vy);
            line(r,compassX,compassY,compassX+vx/norm*10,compassY+vy/norm*10,0xffffffff);
            Component northLabel=Component.translatable("yangworldmap.ui.north");
            int nw=r.textWidth(northLabel), nh=r.fontHeight();
            int nx=ir(compassX+vx/norm*16), ny=ir(compassY+vy/norm*16);
            r.fill(nx-nw/2-2,ny-nh/2-1,nw+4,nh+2,0x90101318);
            r.text(northLabel,nx-nw/2,ny-nh/2,0xffffffff,true);
            int sidebarOffset=s.sidebarOpen?Math.max(156,Math.min(280,(int)Math.round(b.width()*.48)))+12:0;
            scaleBar(r,b.x()+10+sidebarOffset,b.bottom()-50,s.isometric?s.zoom*Math.sqrt(5):s.zoom);
            s.hover="";
            if(b.contains(c.mouseX(),c.mouseY())) {
                Waypoint w=waypointAt(c,m,s,c.mouseX(),c.mouseY()); RadarContact contact=radarAt(c,m,s,c.mouseX(),c.mouseY());
                Coordinates.Position player=m.currentPosition();
                boolean hideCoordinates=bool(m,"privacy.hideCoordinates",d);
                if(w!=null) s.hover=w.name+" · "+w.type+(player==null?"":" · "+Math.round(Math.hypot(w.x-player.x(),w.z-player.z()))+"m")+(hideCoordinates?"":" · "+(w.y==null?Component.translatable("yangworldmap.ui.height_unknown").getString():player==null || player.y()==null?String.format(java.util.Locale.ROOT,"Y %.0f",w.y):String.format(java.util.Locale.ROOT,"Y %.0f (Δ %+.0f)",w.y,w.y-player.y())));
                else if(contact!=null) s.hover=(radarNames(m,d,contact.category())?contact.name()+" · ":"")+contact.type()+(player==null?"":" · "+Math.round(Math.hypot(contact.x()-player.x(),contact.z()-player.z()))+"m")+(hideCoordinates?"":" · "+(player==null || player.y()==null?String.format(java.util.Locale.ROOT,"Y %.0f",contact.y()):String.format(java.util.Locale.ROOT,"Y %.0f (Δ %+.0f)",contact.y(),contact.y()-player.y())));
                else if(!hideCoordinates && s.cursorX!=null && s.cursorZ!=null) {MapColumn col=m.terrain().column(d,s.displayedLayer(),floor(s.cursorX),floor(s.cursorZ)); s.hover=String.format(java.util.Locale.ROOT,"%d, %s, %d",floor(s.cursorX),s.cursorY==null?"?":Integer.toString(floor(s.cursorY)),floor(s.cursorZ)); if(col!=null) s.hover+=" · "+Component.translatable("yangworldmap.ui.recorded_at",RECORDED_TIME.format(java.time.Instant.ofEpochMilli(col.recordedAt()))).getString();}
            }
            if(b.contains(c.mouseX(),c.mouseY()) && s.cursorX!=null) {
                s.hover+=(s.hover.isEmpty()?"":" · ")+Component.translatable("yangworldmap.ui.region_state."+s.cursorStatus).getString();
                if("error".equals(s.cursorStatus)||"readonly".equals(s.cursorStatus)) r.text("!",ir(c.mouseX())+8,ir(c.mouseY())+8,0xffff9966,true);
            }
            s.status=s.hover;
            if(s.isometric && s.status.isEmpty() && c.state("map.isoCache") instanceof IsometricCache cache) {
                int[] p=cache.progress(); if(p[1]>0 && p[0]<p[1]) s.status=Component.translatable("yangworldmap.ui.iso_loading",p[0],p[1]).getString();
            }
            r.popClip();
        }
        private static boolean menuClick(WidgetContext c,MapClient m,MapViewState s,PixelRect menu,double x,double y) {
                if(menu.contains(x,y)) {
                    int offset=(int)(y-menu.y())-MENU_HEADER; if(offset<0) return true; int item=offset/MENU_ROW; MenuContext target=(MenuContext)c.state("map.menuContext"); Waypoint selected=target.waypoint();
                    String[] actions=menuActions(c); if(item<0 || item>=actions.length) return false;
                    String action=actions[item];
                    boolean personal=selected!=null && m.waypoints().contains(selected);
                    switch(action) {
                        case "edit" -> {if(personal)m.editWaypoint(selected);}
                        case "navigate" -> {
                            if(selected!=null) s.navigateTo(selected);
                            else { Waypoint p=m.newWaypoint(target.x(),target.y(),target.z(),target.dimension(),"map"); p.name=Component.translatable("yangworldmap.client.temporary_target").getString(); p.type="temporary"; s.navigateTo(p); }
                        }
                        case "teleport" -> {
                            if(selected!=null && m.teleportTo(selected)) {
                                m.notify("yangworldmap.ui.exploration.teleported", selected.name, "success");
                                var scr=Minecraft.getInstance().screen; if(scr!=null) scr.onClose();
                            }
                        }
                        case "cancel_navigation" -> s.clearTarget();
                        case "hide" -> {if(personal){selected.enabled=false;m.saveWaypoint(selected);}}
                        case "delete" -> {if(personal)m.deleteWaypoint(selected);}
                        case "share" -> m.share(selected!=null ? selected : m.newWaypoint(target.x(),target.y(),target.z(),target.dimension(),"map"));
                        case "create" -> m.createWaypoint(target.x(),target.y(),target.z(),target.dimension(),target.y()==null?"unknown":"map");
                        case "copy_coordinates" -> {
                            Minecraft.getInstance().keyboardHandler.setClipboard(String.format(java.util.Locale.ROOT,"%d %s %d",floor(target.x()),target.y()==null?"?":Integer.toString(floor(target.y())),floor(target.z())));
                            m.notify("yangworldmap.ui.coordinates_copied","","info");
                        }
                        case "retry_region" -> m.terrain().retryRegion(target.dimension(),target.isometric() || "surface".equals(target.mode()) ? -1 : target.layer(),Math.floorDiv(floor(target.x()),512),Math.floorDiv(floor(target.z()),512));
                        case "rebuild_region", "confirm_rebuild_region" -> {
                            if(!Boolean.TRUE.equals(c.state("map.confirmRebuild"))) { c.putState("map.confirmRebuild",true); return true; }
                            else { c.putState("map.confirmRebuild",false); m.terrain().rebuildRegion(target.dimension(),target.isometric() || "surface".equals(target.mode()) ? -1 : target.layer(),Math.floorDiv(floor(target.x()),512),Math.floorDiv(floor(target.z()),512)).whenComplete((unused,error)->Minecraft.getInstance().execute(()->{
                                if(error!=null)m.notify("yangworldmap.ui.region_rebuild_failed",java.util.Objects.toString(error.getMessage(),""),"error");
                                else m.notify("yangworldmap.ui.region_rebuild_queued","","success");
                            })); }
                        }
                        default -> {}
                    }
                    return false;
                }
            return false;
        }
        public boolean mousePressed(WidgetContext c, MouseButtonEvent e, boolean doubleClick) {
            MapClient m=MapClient.get(); if(m==null || !c.bounds().contains(e.x(),e.y())) return false;
            MapViewState s=state(c); s.synchronize(); s.setIsometric(s.isometric);
            if(!bool(m,"worldmap.enabled",dim(s,m)) || s.disabledLayerKey(m,dim(s,m),s.displayedLayer())!=null) return false;
            c.requestFocus();
            if(e.button()==0) { c.putState("map.press",new Press(e.x(),e.y(),e.x(),e.y(),doubleClick,false)); return true; }
            if(e.button()==1) {
                Waypoint selected=waypointAt(c,m,s,e.x(),e.y()); s.selectOnCanvas(selected,c.view());
                double[] p=pick(c,m,s,e.x(),e.y());
                if(p==null) {
                    if(selected!=null) p=selected.y==null ? new double[]{selected.x,selected.z} : new double[]{selected.x,selected.z,selected.y};
                    else if(s.isometric) p=isometricZoomFallback(s,e.x()-cx(c.bounds()),e.y()-cy(c.bounds()));
                    else return false;
                }
                c.putState("map.confirmRebuild",false);
                MapColumn col=m.terrain().column(dim(s,m),s.displayedLayer(),floor(p[0]),floor(p[1]));
                Double contextY=col==null?(p.length>2?p[2]:selected!=null?selected.y:null):s.isometric&&p.length>2?p[2]:(double)col.height();
                if(!c.fire("contextMenu",new Coordinates.Position(p[0],contextY,p[1],dim(s,m)))) {
                    c.putState("map.menuContext",new MenuContext(m,m.terrain(),Minecraft.getInstance().level,connectionGeneration(),m.instanceId(),dim(s,m),s.layer,s.mode,s.isometric,p[0],contextY,p[1],selected,selected!=null && m.waypoints().contains(selected)));
                    openMenu(c,s,e.x(),e.y());
                }
                return true;
            }
            return false;
        }
        public boolean mouseReleased(WidgetContext c, MouseButtonEvent e) {
            if(e.button()!=0 || !(c.state("map.press") instanceof Press press)) return false;
            c.putState("map.press",null);
            MapClient m=MapClient.get(); if(m==null || press.dragged() || !c.bounds().contains(e.x(),e.y())) return true;
            MapViewState s=state(c); s.synchronize(); s.setIsometric(s.isometric);
            if(!bool(m,"worldmap.enabled",dim(s,m)) || s.disabledLayerKey(m,dim(s,m),s.displayedLayer())!=null) return true;
            s.selectOnCanvas(waypointAt(c,m,s,press.x(),press.y()),c.view());
            RadarContact contact=radarAt(c,m,s,press.x(),press.y());
            if(s.selectedWaypoint==null && contact!=null && contact.category().equals("player")) { m.trackPlayer(contact.id()); m.notify("yangworldmap.ui.tracking_player",contact.name(),"info"); }
            else if(press.doubleClick()) { double[] p=pick(c,m,s,press.x(),press.y()); if(p!=null) s.center(p[0],p[1]); }
            return true;
        }
        public boolean mouseDragged(WidgetContext c, MouseButtonEvent e,double dx,double dy) {
            if(e.button()!=0) return false; MapViewState s=state(c); MapClient m=MapClient.get(); if(!bool(m,"worldmap.enabled",dim(s,m))) return false;
            double stepDx=dx, stepDy=dy;
            if(c.state("map.press") instanceof Press press) {
                if(!press.dragged() && Math.hypot(e.x()-press.x(),e.y()-press.y())<4.0) return true;
                stepDx=e.x()-press.lastX(); stepDy=e.y()-press.lastY();
                c.putState("map.press",new Press(press.x(),press.y(),e.x(),e.y(),press.doubleClick(),true));
            }
            if(s.isometric) { double[] p=unrotate((stepDy/s.zoom+stepDx/(2*s.zoom))/2,(stepDy/s.zoom-stepDx/(2*s.zoom))/2,s.orientation); s.center(s.centerX-p[0],s.centerZ-p[1]); }
            else s.center(s.centerX-stepDx/s.zoom,s.centerZ-stepDy/s.zoom); return true;
        }
        public boolean mouseScrolled(WidgetContext c,double x,double y,double sx,double sy) {
            MapClient m=MapClient.get(); if(m==null || sy==0) return false; MapViewState s=state(c); s.synchronize(); s.setIsometric(s.isometric); if(!bool(m,"worldmap.enabled",dim(s,m)) || s.disabledLayerKey(m,dim(s,m),s.displayedLayer())!=null) return false;
            if(s.following) { s.zoomFollowing(s.targetZoom()*Math.pow(1.2,sy),bool(m,"worldmap.smoothZoom",dim(s,m))); return true; }
            double[] before=pick(c,m,s,x,y);
            if(before==null && s.isometric) {
                before=isometricZoomFallback(s,x-cx(c.bounds()),y-cy(c.bounds()));
            }
            if(before==null) return false;
            if(s.isometric) {
                double dx=x-cx(c.bounds()),dy=y-cy(c.bounds());
                double[] offset=unrotate((dy+dx/2)/2,(dy-dx/2)/2,s.orientation);
                double h=before.length>2?before[2]:64;
                double[] height=unrotate((h-64)*s.heightScale,(h-64)*s.heightScale,s.orientation);
                s.zoomAround(s.targetZoom()*Math.pow(1.2,sy),before[0]-height[0],before[1]-height[1],offset[0],offset[1],bool(m,"worldmap.smoothZoom",dim(s,m)));
            } else s.zoomAround(s.targetZoom()*Math.pow(1.2,sy),before[0],before[1],x-cx(c.bounds()),y-cy(c.bounds()),bool(m,"worldmap.smoothZoom",dim(s,m)));
            return true;
        }
        public boolean keyPressed(WidgetContext c,KeyEvent e) {
            MapClient m=MapClient.get(); if(m==null) return false; MapViewState s=state(c);
            return handleKey(c.view(), c.bounds(), c.mouseX(), c.mouseY(), e, m, s);
        }
        static boolean handleKey(dev.fallacy.lib.ui.runtime.UiView view, PixelRect b, double mx, double my, KeyEvent e, MapClient m, MapViewState s) {
            s.synchronize(); s.setIsometric(s.isometric); if(!bool(m,"worldmap.enabled",dim(s,m))) return false;
            double step=32/s.zoom;
            double panDx=0, panDy=0;
            if(MapKeys.matches("pan_right",e)) panDx=step;
            else if(MapKeys.matches("pan_left",e)) panDx=-step;
            else if(MapKeys.matches("pan_down",e)) panDy=step;
            else if(MapKeys.matches("pan_up",e)) panDy=-step;
            if(panDx!=0 || panDy!=0) {
                if(s.isometric) {
                    double[] p=unrotate((panDy+panDx/2.0)/2.0,(panDy-panDx/2.0)/2.0,s.orientation);
                    s.center(s.centerX+p[0],s.centerZ+p[1]);
                } else s.center(s.centerX+panDx,s.centerZ+panDy);
                return true;
            }
            if(MapKeys.matches("zoom_in",e) || MapKeys.matches("zoom_out",e)) {
                double factor=MapKeys.matches("zoom_in",e)?1.2:(1.0/1.2);
                boolean smooth=bool(m,"worldmap.smoothZoom",dim(s,m));
                if(s.following) s.zoomFollowing(s.targetZoom()*factor,smooth);
                else s.zoomAround(s.targetZoom()*factor,s.centerX,s.centerZ,0,0,smooth);
                return true;
            }
            if(MapKeys.matches("follow",e)) s.followPlayer();
            else if(MapKeys.matches("help",e)) {moe.liar.yangworldmap.client.ui.MapUi.toggleHelp();}
            else if(MapKeys.matches("jump",e) && e.hasControlDown()) { if(view!=null) view.requestFocus("search"); }
            else if(MapKeys.matches("rotate_left",e) && s.isometric) s.rotate(-1);
            else if(MapKeys.matches("rotate_right",e) && s.isometric) s.rotate(1);
            else if(MapKeys.matches("layer_up",e) && !s.isometric) s.stepLayer(1);
            else if(MapKeys.matches("layer_down",e) && !s.isometric) s.stepLayer(-1);
            else if(MapKeys.matches("create",e)) {
                if(b==null || !b.contains(mx,my) || s.disabledLayerKey(m,dim(s,m),s.displayedLayer())!=null) return false;
                double dx=(mx-cx(b))/(2*s.zoom), dy=(my-cy(b))/s.zoom;
                double[] p;
                if(!s.isometric) p=new double[]{s.centerX+(mx-cx(b))/s.zoom,s.centerZ+(my-cy(b))/s.zoom};
                else {
                    p=null;
                    int[] bounds=m.terrain().recordedHeightBounds(dim(s,m),-1);
                    if(bounds!=null) {
                        double bestDepth=Double.NEGATIVE_INFINITY;
                        for(int h=bounds[0]-128;h<=bounds[1];h++) {
                            double sum=dy+(h-64)*2*s.heightScale; double[] v=unrotate((sum+dx)/2,(sum-dx)/2,s.orientation);
                            int baseX=floor(s.centerX+v[0]), baseZ=floor(s.centerZ+v[1]);
                            for(int ox=-1;ox<=1;ox++) for(int oz=-1;oz<=1;oz++) {
                                int wx=baseX+ox, wz=baseZ+oz; MapColumn col=m.terrain().column(dim(s,m),-1,wx,wz); if(col==null) continue;
                                double[] top=project(b,s,wx,wz,col.height()); double vertical=my-top[1], horizontal=mx-top[0], half=2*s.zoom;
                                boolean hit=Math.abs(horizontal)/half+Math.abs(vertical)/s.zoom<=1;
                                double[] side=rotate(horizontal>=0?1:0,horizontal>=0?0:1,-s.orientation);
                                MapColumn neighbor=m.terrain().column(dim(s,m),-1,wx+(int)side[0],wz+(int)side[1]);
                                int depth=Math.max(0,Math.min(neighbor==null?4:128,col.height()-(neighbor==null?col.height()-4:neighbor.height())));
                                hit |= Math.abs(horizontal)<=half && vertical>=0 && vertical<=depth*2*s.heightScale*s.zoom;
                                double[] rotated=rotate(wx-s.centerX,wz-s.centerZ,s.orientation); double order=rotated[0]+rotated[1];
                                if(hit && order>bestDepth) { bestDepth=order; p=new double[]{wx,wz,col.height()-Math.max(0,Math.min(depth,Math.floor(vertical/(2*s.heightScale*s.zoom))))}; }
                            }
                        }
                    }
                    if(p==null) p=isometricZoomFallback(s,mx-cx(b),my-cy(b));
                }
                MapColumn col=m.terrain().column(dim(s,m),s.displayedLayer(),floor(p[0]),floor(p[1]));
                Double yVal=col==null?(p.length>2?p[2]:null):s.isometric&&p.length>2?p[2]:(double)col.height();
                m.createWaypoint(floor(p[0]),yVal==null?null:Math.floor(yVal),floor(p[1]),dim(s,m),col==null?"unknown":"map");
            }
            else return false;
            return true;
        }
    }
    private static final class Minimap implements WidgetType {
        private static MinimapCache sharedMinimapCache;
        static void closeSharedCache() { if (sharedMinimapCache != null) { sharedMinimapCache.close(); sharedMinimapCache = null; } }
        public String id(){return "yangworldmap:minimap_view";} public LayoutKind layoutKind(){return LayoutKind.LEAF;}
        public void unmounted(WidgetContext c) { if(c.state("map.minimapCache") instanceof MinimapCache cache) cache.close(); c.putState("map.minimapCache",null); }
        private void suspend(WidgetContext c, boolean liveHud) { if(!liveHud) { if(c.state("map.minimapCache") instanceof MinimapCache cache) cache.close(); c.putState("map.minimapCache",null); } }
        public void render(WidgetContext c) { draw(c,c.bounds(),null); }
        /** Draws the live minimap into {@code b}; the layout editor reuses it at the draft position. */
        void draw(WidgetContext c,PixelRect b,Double opacity) {
            MapViewState view=state(c);
            boolean liveHud=view.hudPreviewSetting==null && opacity==null;
            MapClient m=MapClient.get(); if(m==null || m.terrain()==null || m.currentPosition()==null || m.dimension()==null) { suspend(c,liveHud); return; }
            if(!m.active()) { suspend(c,liveHud); return; }
            String d=m.dimension(); int displayedLayer=m.minimapCaveMode()?m.layer():-1;
            if(!bool(m,"minimap.enabled",d)) { suspend(c,liveHud); return; }
            if(b.width()==0||b.height()==0) { suspend(c,liveHud); return; }
            String activePreset=view.hudPreviewSetting==null?text(m,"minimap.preset.active",d):(String)view.hudPreviewSetting.apply("minimap.preset.active"); boolean usePreset=!activePreset.equals("none");
            String preset="minimap.preset."+activePreset+".";
            String shapeKey=usePreset?preset+"shape":"minimap.shape";
            boolean circle="circle".equals(view.hudPreviewSetting==null?text(m,shapeKey,d):view.hudPreviewSetting.apply(shapeKey));
            UiRenderContext r=c.render();
            double chatOpacity = Minecraft.getInstance().screen instanceof net.minecraft.client.gui.screens.ChatScreen
                    && "fade".equals(text(m,"minimap.chatVisibility",d)) ? 0.35 : 1.0;
            int tint=((int)Math.round((opacity!=null?opacity:m.settings().decimal("minimap.opacity",instance(m),d))*chatOpacity*255)<<24)|0xffffff;
            int alpha=(tint>>>24)&0xff;
            if(view.disabledLayerKey(m,d,displayedLayer)!=null) {
                suspend(c,liveHud);
                int bg=withAlpha(0x14181e, Math.min(alpha, 180));
                if(circle) {
                    for(int y=b.y();y<b.bottom();y++) { int[] chord=ClipShape.ELLIPSE.chord(b,y); if(chord!=null) r.fill(chord[0],y,Math.max(0,chord[1]-chord[0]),1,bg); }
                } else r.fill(b,bg);
                if(bool(m,"minimap.showFrame",d)) frame(r,b,circle,alpha);
                Component msg=Component.translatable("yangworldmap.ui.disabled");
                r.text(msg,ir(cx(b))-r.textWidth(msg)/2,ir(cy(b))-r.fontHeight()/2,withAlpha(0xd0d6e0, alpha),true);
                return;
            }
            Coordinates.Position pos=m.currentPosition();
            if(Minecraft.getInstance().player!=null) {
                var player=Minecraft.getInstance().player;
                var interpolated=player.getPosition(c.delta());
                pos=new Coordinates.Position(interpolated.x,interpolated.y,interpolated.z,d);
            }
            String coverageKey=usePreset?preset+"coverage":"minimap.coverage";
            int coverage=view.hudPreviewSetting==null?integer(m,coverageKey,d):((Number)view.hudPreviewSetting.apply(coverageKey)).intValue();
            if (usePreset) {
                var limit=m.settings().effective("minimap.coverage",instance(m),d);
                if (limit.locked()) coverage=((Number)limit.value()).intValue();
                else {
                    if (limit.min()!=null) coverage=Math.max(coverage,((Number)limit.min()).intValue());
                    if (limit.max()!=null) coverage=Math.min(coverage,((Number)limit.max()).intValue());
                    if (!limit.allowed().isEmpty() && !limit.allowed().contains(coverage)) coverage=((Number)limit.allowed().get(0)).intValue();
                }
            }
            String enlargeMode=view.hudPreviewSetting==null?text(m,"minimap.enlargeMode",d):(String)view.hudPreviewSetting.apply("minimap.enlargeMode");
            if(MapKeys.ENLARGE.isDown() && "area".equals(enlargeMode)) {
                coverage=Math.min(8192,coverage*2);
                var limit=m.settings().effective("minimap.coverage",instance(m),d);
                if(limit.locked()) coverage=((Number)limit.value()).intValue();
                else {
                    if(limit.min()!=null) coverage=Math.max(coverage,((Number)limit.min()).intValue());
                    if(limit.max()!=null) coverage=Math.min(coverage,((Number)limit.max()).intValue());
                    if(!limit.allowed().isEmpty() && !limit.allowed().contains(coverage)) coverage=((Number)limit.allowed().get(0)).intValue();
                }
            }
            double zoom=Math.min(b.width(),b.height())/(double)Math.max(1,coverage);
            String rotateKey=usePreset?preset+"rotate":"minimap.rotate";
            boolean rotating=view.hudPreviewSetting==null?bool(m,rotateKey,d):(Boolean)view.hudPreviewSetting.apply(rotateKey);
            if (usePreset) {
                var rotation=m.settings().effective("minimap.rotate",instance(m),d);
                if (rotation.locked()) rotating=(Boolean)rotation.value();
                else if (!rotation.allowed().isEmpty() && !rotation.allowed().contains(rotating)) rotating=(Boolean)rotation.allowed().get(0);
            }
            float angle=rotating && Minecraft.getInstance().player!=null ? (float)Math.toRadians(180-Minecraft.getInstance().player.getViewYRot(c.delta())) : 0;
            MinimapCache cache;
            if(liveHud) {
                if(sharedMinimapCache==null) sharedMinimapCache=new MinimapCache();
                cache=sharedMinimapCache;
            } else {
                cache=(MinimapCache)c.state("map.minimapCache");
                if(cache==null) {cache=new MinimapCache();c.putState("map.minimapCache",cache);}
            }
            cache.update(m.terrain(),instance(m),d,displayedLayer,pos.x(),pos.z(),coverage,viewRequest(m,view,d,true));
            if(cache.texture()!=null) {
                int side=(int)Math.ceil(Math.hypot(b.width(),b.height()))+2;
                PixelRect mapRect=new PixelRect(ir(cx(b)-side/2.0),ir(cy(b)-side/2.0),side,side);
                double half=side/2.0/zoom, unit=cache.step()*1024.0;
                double baseU=pos.x()/unit-Math.floor(pos.x()/unit),baseV=pos.z()/unit-Math.floor(pos.z()/unit);
                float u0=(float)(baseU-half/unit),v0=(float)(baseV-half/unit);
                float u1=(float)(baseU+half/unit),v1=(float)(baseV+half/unit);
                if(circle) {
                    for(int y=b.y();y<b.bottom();y++) { int[] chord=ClipShape.ELLIPSE.chord(b,y); if(chord==null) continue;
                        r.pushClip(new PixelRect(chord[0],y,Math.max(0,chord[1]-chord[0]),1));
                        if(rotating) r.pushRotation(angle,(float)cx(b),(float)cy(b));
                        r.textureTinted(cache.texture(),mapRect,u0,v0,u1,v1,tint);
                        if(rotating) r.popTransform(); r.popClip();
                    }
                } else {r.pushClip(b); if(rotating)r.pushRotation(angle,(float)cx(b),(float)cy(b)); r.textureTinted(cache.texture(),mapRect,u0,v0,u1,v1,tint); if(rotating)r.popTransform(); r.popClip();}
            } else {
                int bg=withAlpha(0x161a20, Math.min(alpha, 180));
                if(circle) {
                    for(int y=b.y();y<b.bottom();y++) { int[] chord=ClipShape.ELLIPSE.chord(b,y); if(chord!=null) r.fill(chord[0],y,Math.max(0,chord[1]-chord[0]),1,bg); }
                } else r.fill(b,bg);
            }
            boolean showNorth=bool(m,"minimap.showNorth",d);
            double northAx=Math.sin(angle), northAy=-Math.cos(angle);
            double northRadius=Math.min(b.width(),b.height())/2.0-6; if(!circle) northRadius/=Math.max(Math.abs(northAx),Math.abs(northAy));
            int northX=ir(cx(b)+northAx*northRadius), northY=ir(cy(b)+northAy*northRadius);
            r.pushClip(b); Waypoint target=target(m,d); List<double[]> arrowPositions=new ArrayList<>();
            for(Waypoint w:shownPoints(m,view,d,true)) {
                double dx=(w.x-pos.x())*zoom,dz=(w.z-pos.z())*zoom; double px=dx*Math.cos(angle)-dz*Math.sin(angle), py=dx*Math.sin(angle)+dz*Math.cos(angle);
                double limit=Math.min(b.width(),b.height())/2.0-5, dist=circle?Math.hypot(px,py):Math.max(Math.abs(px),Math.abs(py));
                if(dist>limit) {
                    if(w==target ? !bool(m,"minimap.showTargetArrow",d) : !bool(m,"minimap.showAllWaypointArrows",d)) continue;
                    double direction=Math.atan2(py,px), ax=0,ay=0; boolean placed=false;
                    double dirX=Math.cos(direction), dirY=Math.sin(direction);
                    for(int attempt=0;attempt<=50;attempt++) {
                        double a=direction+(attempt==0?0:((attempt+1)/2)*(attempt%2==0?-1:1)*Math.PI/180);
                        double vx=Math.cos(a),vy=Math.sin(a), radius=circle?limit:limit/Math.max(Math.abs(vx),Math.abs(vy));
                        double candidateX=cx(b)+vx*radius,candidateY=cy(b)+vy*radius;
                        if(showNorth && Math.hypot(candidateX-northX,candidateY-northY)<11) continue;
                        boolean collision=false;
                        for(double[] used:arrowPositions) if(Math.hypot(candidateX-used[0],candidateY-used[1])<10) {collision=true;break;}
                        if(!collision) {ax=candidateX;ay=candidateY;placed=true;break;}
                    }
                    if(!placed) continue;
                    arrowPositions.add(new double[]{ax,ay});
                    int ac=withAlpha(w.color, alpha);
                    if(w==target) {
                        int shadow=withAlpha(0x0b0d10, alpha);
                        line(r,ax,ay+1,ax-dirX*8-dirY*4,ay-dirY*8+dirX*4+1,shadow);
                        line(r,ax,ay+1,ax-dirX*8+dirY*4,ay-dirY*8-dirX*4+1,shadow);
                    }
                    line(r,ax,ay,ax-dirX*8-dirY*4,ay-dirY*8+dirX*4,ac);
                    line(r,ax,ay,ax-dirX*8+dirY*4,ay-dirY*8-dirX*4,ac);
                    continue;
                }
                waypointMarker(r,w,cx(b)+px,cy(b)+py,w==target?7:5,alpha);
                if(w.y!=null && pos.y()!=null && Math.abs(w.y-pos.y())>4) {
                    int direction=w.y>pos.y()?-1:1;
                    line(r,cx(b)+px+5,cy(b)+py,cx(b)+px+5,cy(b)+py+direction*4,withAlpha(w.color, alpha));
                }
            }
            if(view.showRadar) for(RadarContact contact:m.radar(c.delta())) {double dx=(contact.x()-pos.x())*zoom,dz=(contact.z()-pos.z())*zoom;double px=dx*Math.cos(angle)-dz*Math.sin(angle),py=dx*Math.sin(angle)+dz*Math.cos(angle); double limit=Math.min(b.width(),b.height())/2.0-3; if((circle?Math.hypot(px,py):Math.max(Math.abs(px),Math.abs(py)))<=limit)radarMarker(r,m,contact,cx(b)+px,cy(b)+py,d,alpha);}
            if(view.showTeam && bool(m,"player.teamPositions",d)) for(var contact:m.teamPositions()) if(Objects.equals(d,contact.dimension()) && contact.expiresAt()>System.currentTimeMillis()) {
                double dx=(contact.x()-pos.x())*zoom,dz=(contact.z()-pos.z())*zoom;
                double px=dx*Math.cos(angle)-dz*Math.sin(angle),py=dx*Math.sin(angle)+dz*Math.cos(angle),limit=Math.min(b.width(),b.height())/2.0-3;
                if((circle?Math.hypot(px,py):Math.max(Math.abs(px),Math.abs(py)))<=limit) dot(r,cx(b)+px,cy(b)+py,4,withAlpha(0x70d0ff,alpha));
            }
            playerArrow(r,cx(b),cy(b),rotating?180:Minecraft.getInstance().player==null?0:Minecraft.getInstance().player.getViewYRot(c.delta()),alpha); r.popClip();
            if(bool(m,"minimap.showFrame",d)) frame(r,b,circle,alpha);
            if(showNorth) {
                r.fill(northX-5,northY-5,10,10,(Math.min(alpha,200)<<24)|0x101318);
                Component n=Component.translatable("yangworldmap.ui.north"); r.text(n,northX-r.textWidth(n)/2+1,northY-4,withAlpha(0xff5555,alpha),true);
            }
        }
        /** Two-tone rim so the minimap reads against any terrain. */
        private static void frame(UiRenderContext r,PixelRect b,boolean circle,int alpha) {
            int dark=(Math.min(255,alpha+40)<<24)|0x0b0d10, light=(Math.min(200,alpha)<<24)|0xa0a8b4;
            if(!circle) { r.outline(b,1,dark); r.outline(new PixelRect(b.x()+1,b.y()+1,Math.max(0,b.width()-2),Math.max(0,b.height()-2)),1,light); return; }
            double rx=b.width()/2.0, ry=b.height()/2.0; int steps=(int)Math.max(64,Math.ceil(Math.PI*(rx+ry)*1.5));
            for(int i=0;i<steps;i++) { double a=i*Math.PI*2/steps, cs=Math.cos(a), sn=Math.sin(a);
                r.fill(ir(cx(b)+cs*(rx-1)-.5),ir(cy(b)+sn*(ry-1)-.5),1,1,dark);
                r.fill(ir(cx(b)+cs*(rx-2)-.5),ir(cy(b)+sn*(ry-2)-.5),1,1,light);
            }
        }
    }
    /** Minimap information band: shadowed lines on a translucent backing so they stay legible over bright terrain. */
    private static final class Info implements WidgetType {
        public String id(){return "yangworldmap:minimap_info";} public LayoutKind layoutKind(){return LayoutKind.LEAF;}
        public void render(WidgetContext c) {
            Object raw=c.isBound("text")?c.bound("text",c.property("text")):c.property("text");
            String text=raw==null?"":raw.toString(); if(text.isBlank()) return;
            Object rawOpacity=c.isBound("opacity")?c.bound("opacity",c.property("opacity")):c.property("opacity");
            double op=rawOpacity instanceof Number n ? Math.max(0.0, Math.min(1.0, n.doubleValue())) : 1.0;
            if(!c.isBound("opacity")) {
                MapClient mcClient=MapClient.get();
                if(mcClient!=null && mcClient.active() && mcClient.dimension()!=null
                        && Minecraft.getInstance().screen instanceof net.minecraft.client.gui.screens.ChatScreen
                        && "fade".equals(text(mcClient,"minimap.chatVisibility",mcClient.dimension()))) op=0.35;
            }
            if(op<=0.01) return;
            int bgColor=Math.max(1,(int)Math.round(0x90*op))<<24;
            int textColor=(Math.max(4,(int)Math.round(255*op))<<24)|0xffffff;
            UiRenderContext r=c.render(); PixelRect b=c.bounds(); int y=b.y()+1;
            for(var seq:Minecraft.getInstance().font.split(Component.literal(text),Math.max(1,b.width()-6))) {
                if(y+r.fontHeight()>b.bottom()) return;
                int w=r.textWidth(seq);
                int x=b.x()+Math.max(0,(b.width()-w)/2);
                r.fill(x-3,y-1,w+6,r.fontHeight()+2,bgColor);
                r.text(seq,x,y,textColor,true); y+=r.fontHeight()+3;
            }
        }
    }
    /** Layout editor surface: shows the real minimap at the draft position; drag moves it, the wheel resizes it. */
    private static final class Preview implements WidgetType {
        private static final int MARGIN=4, SNAP=6, ACCENT=0xfff2b33d;
        private final Minimap minimap=new Minimap();
        public String id(){return "yangworldmap:hud_preview";} public LayoutKind layoutKind(){return LayoutKind.LEAF;}
        public void unmounted(WidgetContext c) { minimap.unmounted(c); }
        private double scale(WidgetContext c) {var window=Minecraft.getInstance().getWindow(); return Math.max(.01,Math.min(c.bounds().width()/(double)Math.max(1,window.getGuiScaledWidth()),c.bounds().height()/(double)Math.max(1,window.getGuiScaledHeight())));}
        private static int screenW(){return Minecraft.getInstance().getWindow().getGuiScaledWidth();}
        private static int screenH(){return Minecraft.getInstance().getWindow().getGuiScaledHeight();}
        private static String information(MapViewState s) {
            return s.hudPreviewInfo==null ? "" : java.util.Objects.toString(s.hudPreviewInfo.get(), "");
        }
        private static int informationHeight(MapViewState s) {
            if(s.hudPreviewInfoHeight>=0) return s.hudPreviewInfoHeight;
            int side=Math.max(0,ir(s.hudPreviewSize));
            return Math.min(Math.max(0,screenH()-8-side),moe.liar.yangworldmap.client.ui.MinimapSizing.informationHeight(information(s),side));
        }
        /** Minimap plus its information band, in preview pixels. */
        private PixelRect frame(WidgetContext c) {
            PixelRect b=c.bounds(); MapViewState s=state(c); double scale=scale(c);
            int side=Math.max(4,ir(s.hudPreviewSize*scale)), height=side+ir(informationHeight(s)*scale);
            int x=Math.max(b.x(),Math.min(b.right()-side,b.x()+ir(s.hudX*scale))), y=Math.max(b.y(),Math.min(b.bottom()-height,b.y()+ir(s.hudY*scale)));
            return new PixelRect(x,y,Math.min(side,b.width()),Math.min(height,b.height()));
        }
        public void render(WidgetContext c) {
            PixelRect b=c.bounds(); MapViewState s=state(c); var r=c.render(); r.fill(b,0x30000000);
            if(s.hudPreviewRefresh!=null) s.hudPreviewRefresh.run();
            PixelRect f=frame(c); int side=f.width(); PixelRect map=new PixelRect(f.x(),f.y(),side,Math.min(side,f.height()));
            boolean dragging=c.state("hud.grab") instanceof double[];
            int[] guides=c.state("hud.guides") instanceof int[] g ? g : null;
            if(dragging && guides!=null) {
                if(guides[0]>=0) r.fill(new PixelRect(guides[0],b.y(),1,b.height()),ACCENT);
                if(guides[1]>=0) r.fill(new PixelRect(b.x(),guides[1],b.width(),1),ACCENT);
            }
            // Placeholder under the live map: visible when the minimap is disabled or still loading.
            r.fill(map,0x80202226);
            MapClient m=MapClient.get();
            if(m!=null && m.terrain()!=null && m.currentPosition()!=null) minimap.draw(c,map,Math.max(0,Math.min(1,s.hudPreviewOpacity)));
            String info=information(s); int bandHeight=Math.max(0,f.height()-side);
            double infoOp=Math.max(0.0, Math.min(1.0, s.hudPreviewOpacity));
            if(!info.isBlank() && bandHeight>0 && infoOp>0.01) {
                int logicalSide=Math.max(1,ir(s.hudPreviewSize));
                int logicalHeight=informationHeight(s), y=f.y()+side+1;
                int infoBg=Math.max(1,(int)Math.round(0x90*infoOp))<<24;
                int infoText=(Math.max(4,(int)Math.round(255*infoOp))<<24)|0xffffff;
                r.pushClip(new PixelRect(f.x(),f.y()+side,f.width(),bandHeight));
                r.pushTransform((float)scale(c),f.x(),f.y()+side);
                for(var line:Minecraft.getInstance().font.split(Component.literal(info),Math.max(1,logicalSide-6))) {
                    if(y+r.fontHeight()>f.y()+side+logicalHeight) break;
                    int width=r.textWidth(line), x=f.x()+Math.max(0,(logicalSide-width)/2);
                    r.fill(x-3,y-1,width+6,r.fontHeight()+2,infoBg);
                    r.text(line,x,y,infoText,true); y+=r.fontHeight()+3;
                }
                r.popTransform(); r.popClip();
            }
            boolean hover=f.contains(c.mouseX(),c.mouseY());
            r.outline(f,1,dragging||hover?ACCENT:0x99ffffff);
            r.text(Math.round(s.hudPreviewSize)+" px",f.x()+3,f.y()+3,0xffffffff,true);
        }
        public com.mojang.blaze3d.platform.cursor.CursorType cursor(WidgetContext c) { return c.state("hud.grab") instanceof double[] || frame(c).contains(c.mouseX(),c.mouseY()) ? com.mojang.blaze3d.platform.cursor.CursorTypes.RESIZE_ALL : null; }
        public boolean mousePressed(WidgetContext c,MouseButtonEvent e,boolean doubleClick){
            if(e.button()!=0) return false; PixelRect f=frame(c); if(!f.contains(e.x(),e.y())) return false;
            MapViewState s=state(c); double scale=scale(c);
            c.putState("hud.grab",new double[]{(e.x()-c.bounds().x())/scale-s.hudX,(e.y()-c.bounds().y())/scale-s.hudY}); return true;
        }
        public boolean mouseReleased(WidgetContext c,MouseButtonEvent e){ boolean had=c.state("hud.grab")!=null; c.putState("hud.grab",null); c.putState("hud.guides",null); return had; }
        public void pointerCancelled(WidgetContext c){ c.putState("hud.grab",null); c.putState("hud.guides",null); }
        public boolean mouseDragged(WidgetContext c,MouseButtonEvent e,double dx,double dy){
            if(e.button()!=0 || !(c.state("hud.grab") instanceof double[] grab)) return false;
            MapViewState s=state(c); double scale=scale(c); int side=ir(s.hudPreviewSize), height=side+informationHeight(s);
            int x=ir((e.x()-c.bounds().x())/scale-grab[0]), y=ir((e.y()-c.bounds().y())/scale-grab[1]);
            int maxX=Math.max(0,screenW()-side), maxY=Math.max(0,screenH()-height);
            int gx=-1, gy=-1;
            // Snap to the screen margins and centre lines; the guide shows which one caught.
            int[] xs={MARGIN,maxX-MARGIN,(screenW()-side)/2}, ys={MARGIN,maxY-MARGIN,(screenH()-height)/2};
            int[] xg={MARGIN,screenW()-MARGIN,screenW()/2}, yg={MARGIN,screenH()-MARGIN,screenH()/2};
            for(int i=0;i<3;i++) if(Math.abs(x-xs[i])<=SNAP) { x=xs[i]; gx=c.bounds().x()+ir(xg[i]*scale); break; }
            for(int i=0;i<3;i++) if(Math.abs(y-ys[i])<=SNAP) { y=ys[i]; gy=c.bounds().y()+ir(yg[i]*scale); break; }
            s.hudX=Math.max(0,Math.min(maxX,x)); s.hudY=Math.max(0,Math.min(maxY,y));
            c.putState("hud.guides",new int[]{gx,gy});
            c.fire("move",new int[]{s.hudX,s.hudY}); return true;
        }
        public boolean mouseScrolled(WidgetContext c,double mouseX,double mouseY,double scrollX,double scrollY){
            if(scrollY==0 || !frame(c).contains(mouseX,mouseY)) return false;
            MapViewState s=state(c); int size=(int)Math.max(32,Math.min(1024,Math.round(s.hudPreviewSize)+Math.signum(scrollY)*8));
            if(s.hudPreviewResize!=null) s.hudPreviewResize.accept(size); else s.hudPreviewSize=size;
            return true;
        }
    }
}
