package moe.liar.yangworldmap.client.ui;

import java.nio.file.Files;
import java.util.List;
import moe.liar.yangworldmap.config.MapSettings;
import moe.liar.yangworldmap.config.ServerPolicy;

/** Client smoke checks for the HUD editor's local scopes and sizing. */
public final class HudExperienceSmoke {
    private HudExperienceSmoke() {}
    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    public static void run() {
        if (!Boolean.getBoolean("yangworldmap.worldSmoke")) throw new IllegalStateException("World smoke is disabled");
        try {
            var root=Files.createTempDirectory("ywm-hud-smoke");
            try {
                var settings=new MapSettings(root);
                settings.setGlobal("minimap.size",180);
                settings.setWorld("smoke-world","minimap.size",220);
                settings.setGlobal("minimap.preset.large.shape","circle");
                settings.setWorld("smoke-world","minimap.preset.large.shape","square");
                var cleanDraft=new HudEditorUi.Draft(settings,"clean-world","minecraft:overworld");
                check(cleanDraft.scope.equals("global"),"editor without world overrides must default to global scope");
                var draft=new HudEditorUi.Draft(settings,"smoke-world","minecraft:overworld");
                draft.preview.hudPreviewInfo=()->"";
                draft.width=800;draft.height=600;
                check(draft.scope.equals("world"),"editor with world overrides must default to world scope");
                draft.load();
                check(draft.scope.equals("world") && draft.preset.equals("none") && draft.size==220,"world scope or none preset not loaded");
                draft.autoSize=true;draft.size=300;draft.place();int automaticSide=draft.side();
                draft.manualSize(260);
                check(!draft.autoSize && draft.side()==260 && draft.side()!=automaticSide,"manual resize did not disable automatic sizing");
                draft.size=240;draft.save();
                check(settings.integer("minimap.size","smoke-world",null)==240 && settings.text("minimap.preset.active","smoke-world",null).equals("none"),"none edit did not remain active");
                draft.scope="global";draft.load();
                check(draft.size==180 && draft.overridden(),"global scope did not load global or report world override");
                draft.selectPreset("large");draft.enlargeMode="area";
                check(draft.preview.hudPreviewSetting.apply("minimap.preset.active").equals("large") && draft.preview.hudPreviewSetting.apply("minimap.preset.large.shape").equals("circle") && draft.preview.hudPreviewSetting.apply("minimap.enlargeMode").equals("area"),"preview ignored scope or draft selection");
                draft.selectPreset("none");draft.autoSize=true;draft.enlargeMode="area";draft.reset();
                check(!draft.autoSize && draft.enlargeMode.equals("detail"),"reset did not restore sizing defaults");
                draft.size=200;draft.save();
                check(settings.integer("minimap.size",null,null)==200 && settings.integer("minimap.size","smoke-world",null)==240,"scope save changed wrong settings");
                draft.selectPreset("large");draft.save();
                check(settings.text("minimap.preset.active",null,null).equals("large"),"explicit preset selection was not saved");
                var policy=new ServerPolicy();var rule=new ServerPolicy.Rule();rule.key="minimap.enlargeMode";rule.mode="force";rule.value="detail";policy.rules.add(rule);settings.setServerPolicy(policy);
                draft.load();draft.opacity=.5;draft.save();
                check(settings.decimal("minimap.opacity",null,null)==.5,"unchanged locked mode blocked opacity save");
                draft.enlargeMode="area";boolean rejected=false;
                try{draft.save();}catch(IllegalStateException expected){rejected=true;}
                check(rejected,"changed locked mode was saved");settings.clearServerPolicy();
                var cap=new ServerPolicy();var limitRule=new ServerPolicy.Rule();limitRule.key="minimap.size";limitRule.mode="limit";limitRule.max=128;cap.rules.add(limitRule);settings.setServerPolicy(cap);
                draft.scope="world";draft.load();draft.selectPreset("none");
                check(draft.size==240,"server limit replaced the stored size preference");
                draft.opacity=.25;draft.save();
                check(((Number)settings.localValue("smoke-world","minimap.size")).intValue()==240 && settings.localValue("smoke-world","minimap.autoSize")==null
                        && settings.localValue("smoke-world","minimap.position")==null && settings.decimal("minimap.opacity","smoke-world",null)==.25,"save rewrote unchanged settings");
                settings.clearServerPolicy();
                check(MinimapSizing.size(300,false,false,160,32,1024,List.of(),200,180,20)==152,"viewport and information sizing");
                check(MinimapSizing.size(100,true,false,160,32,150,List.of(),800,600,0)==150,"enlarged policy limit");
                check(MinimapSizing.size(100,true,true,120,null,null,List.of(),800,600,0)==120,"locked sizing");
                check(MinimapSizing.candidate(220,false,800,600)==220 && MinimapSizing.candidate(220,true,800,600)==180 && MinimapSizing.candidate(100,true,800,600)==100,"automatic size");
                var limit=settings.effective("minimap.size","smoke-world",null);
                check(MinimapSizing.size(300,true,false,limit,800,600,0)==180 && MinimapSizing.size(100,true,true,limit,800,600,0)==200,"shared sizing contract");
                check(MinimapSizing.informationHeight("",100)==0 && MinimapSizing.informationHeight("A long information line that must wrap",50)>MinimapSizing.informationHeight("short",200),"information wrapping");
            } finally {
                try(var paths=Files.walk(root)){paths.sorted(java.util.Comparator.reverseOrder()).forEach(p->{try{Files.deleteIfExists(p);}catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}});}
            }
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }
}
