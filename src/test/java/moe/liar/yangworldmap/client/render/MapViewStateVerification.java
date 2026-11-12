package moe.liar.yangworldmap.client.render;

public final class MapViewStateVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void near(double actual, double expected) {
        check(Math.abs(actual-expected)<1e-9, actual+" != "+expected);
    }
    public static void main(String[] args) {
        MapViewState s=new MapViewState();
        s.zoomAround(8,100,200,30,-20,true);
        s.center(-12,34);
        s.advanceZoom();
        near(s.centerX,-12); near(s.centerZ,34); near(s.targetZoom(),s.zoom);
        s.zoomAround(8,100,200,30,-20,true);
        s.follow(); s.advanceZoom();
        check(s.following && s.targetZoom()==s.zoom,"follow must cancel anchored animation");
        s.centerX=15; s.centerZ=25; s.zoomFollowing(4,true); s.advanceZoom();
        check(s.following && s.targetZoom()==4,"following zoom must keep following and target the requested scale");
        near(s.centerX,15); near(s.centerZ,25);

        s.centerX=10; s.centerZ=-5; s.zoom=2;
        for(int orientation=0;orientation<4;orientation++) {
            s.orientation=orientation;
            double[] p=MapWidgets.isometricZoomFallback(s,48,-16);
            check(p.length==2,"zoom fallback must not claim a terrain height");
            double x=p[0]-s.centerX,z=p[1]-s.centerZ;
            double rx,rz;
            switch(orientation) {
                case 1 -> {rx=-z;rz=x;}
                case 2 -> {rx=-x;rz=-z;}
                case 3 -> {rx=z;rz=-x;}
                default -> {rx=x;rz=z;}
            }
            near((rx-rz)*2*s.zoom,48); near((rx+rz)*s.zoom,-16);
        }
        var none=java.util.List.of();
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,false,100,null,150,none,800,600)==150,"enlargement must respect maximum");
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,true,120,null,null,none,800,600)==120,"enlargement must respect locked size");
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,false,100,null,null,java.util.List.of(100,150),800,600)==100,"enlargement must respect allowed sizes");
        check(moe.liar.yangworldmap.client.ui.MinimapSizing.size(100,true,false,100,null,150,none,100,100)==68,"screen fit applies after policy");
        Object first=new Object(), second=new Object();
        int[] closes={0};
        s.openContextMenu(first,()->{closes[0]++; s.contextMenuClosed(first);});
        s.openContextMenu(second,()->{closes[0]++; s.contextMenuClosed(second);});
        check(closes[0]==1 && s.ownsContextMenu(second),"old close callback must not invalidate replacement");
        s.closeContextMenu();
        check(closes[0]==2 && !s.contextMenuOpen(),"invalidation must close popup");
        var forced=new moe.liar.yangworldmap.config.MapSettings.Effective("surface","cave","server_force",true,null,null,null,java.util.List.of());
        var limited=new moe.liar.yangworldmap.config.MapSettings.Effective("auto","surface","server_limit",false,null,null,null,java.util.List.of("auto","cave"));
        var unrestricted=new moe.liar.yangworldmap.config.MapSettings.Effective("auto","auto","default",false,null,null,null,java.util.List.of());
        check("surface".equals(MapViewState.constrainedMode("cave",forced)),"force must override remote choice");
        check("auto".equals(MapViewState.constrainedMode("surface",limited)),"limit must reject disallowed remote choice");
        check("cave".equals(MapViewState.constrainedMode("cave",limited)),"allowed remote choice must survive limit");
        check("cave".equals(MapViewState.constrainedMode("cave",unrestricted)),"remote choice must not follow unrelated defaults");
        check("mapType.surfaceEnabled".equals(MapViewState.disabledLayerKey(-1,false,true,true)),"surface cache must be blocked");
        check(MapViewState.disabledLayerKey(0,false,true,true)==null,"surface policy must not block a cave layer");
        check("cave.enabled".equals(MapViewState.disabledLayerKey(0,true,false,true)),"disabled caves must block cave layers");
        check("mapType.caveEnabled".equals(MapViewState.disabledLayerKey(3,true,true,false)),"disabled cave type must block cave layers");
        System.out.println("Map view regression checks passed.");
    }
}
