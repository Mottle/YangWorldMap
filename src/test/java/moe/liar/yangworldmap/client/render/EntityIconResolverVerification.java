package moe.liar.yangworldmap.client.render;

final class EntityIconResolverVerification {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void near(float actual, float expected) {
        check(Math.abs(actual - expected) < 1e-9, actual + " != " + expected);
    }
    static void verifyEntityIconResolver() {
        // 1. Humanoid model: head (8x8x8 at 0,0), hat (8x8x8 at 32,0), body (8x12x4 at 16,16) on 64x64.
        var humanoidMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        var humanoidRoot = humanoidMesh.getRoot();
        humanoidRoot.addOrReplaceChild("head",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-4f, -8f, -4f, 8f, 8f, 8f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        humanoidRoot.addOrReplaceChild("hat",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(32, 0).addBox(-4f, -8f, -4f, 8f, 8f, 8f,
                        new net.minecraft.client.model.geom.builders.CubeDeformation(0.5f)),
                net.minecraft.client.model.geom.PartPose.ZERO);
        humanoidRoot.addOrReplaceChild("body",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(16, 16).addBox(-4f, 0f, -2f, 8f, 12f, 4f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var humanoidUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(humanoidMesh, 64, 64).bakeRoot());
        check(humanoidUvs.face() != null && humanoidUvs.overlay() != null,
                "humanoid extractHeadUvs finds both face and hat overlay");
        near(humanoidUvs.face().u0(), 8f / 64f);
        near(humanoidUvs.face().v0(), 8f / 64f);
        near(humanoidUvs.face().u1(), 16f / 64f);
        near(humanoidUvs.face().v1(), 16f / 64f);
        near(humanoidUvs.overlay().u0(), 40f / 64f);
        near(humanoidUvs.overlay().v0(), 8f / 64f);
        near(humanoidUvs.overlay().u1(), 48f / 64f);
        near(humanoidUvs.overlay().v1(), 16f / 64f);

        // 2. Villager model: head (8x10x8 at 0,0) with nose (2x4x2) and hat_rim (16x16x1) ignored.
        var villagerMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        var villagerHead = villagerMesh.getRoot().addOrReplaceChild("head",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-4f, -10f, -4f, 8f, 10f, 8f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        villagerHead.addOrReplaceChild("nose",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(24, 0).addBox(-1f, -3f, -6f, 2f, 4f, 2f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var villagerHat = villagerHead.addOrReplaceChild("hat",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(32, 0).addBox(-4f, -10f, -4f, 8f, 10f, 8f,
                        new net.minecraft.client.model.geom.builders.CubeDeformation(0.5f)),
                net.minecraft.client.model.geom.PartPose.ZERO);
        villagerHat.addOrReplaceChild("hat_rim",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(30, 47).addBox(-8f, -8f, -6f, 16f, 16f, 1f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var villagerUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(villagerMesh, 64, 64).bakeRoot());
        check(villagerUvs.face() != null && villagerUvs.overlay() != null,
                "villager extractHeadUvs finds head and hat while ignoring nose and hat_rim");
        near(villagerUvs.face().u0(), 8f / 64f);
        near(villagerUvs.face().v0(), 8f / 64f);
        near(villagerUvs.face().u1(), 16f / 64f);
        near(villagerUvs.face().v1(), 18f / 64f);
        near(villagerUvs.overlay().u0(), 40f / 64f);
        near(villagerUvs.overlay().v0(), 8f / 64f);
        near(villagerUvs.overlay().u1(), 48f / 64f);
        near(villagerUvs.overlay().v1(), 18f / 64f);

        // 3. Slime-like headless model: falls back to cube front face with no overlay.
        var slimeMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        slimeMesh.getRoot().addOrReplaceChild("cube",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 16).addBox(-3f, 17f, -3f, 6f, 6f, 6f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var slimeUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(slimeMesh, 64, 32).bakeRoot());
        check(slimeUvs.face() != null && slimeUvs.overlay() == null,
                "slime extractHeadUvs falls back to cube face with null overlay");
        near(slimeUvs.face().u0(), 6f / 64f);
        near(slimeUvs.face().v0(), 22f / 32f);
        near(slimeUvs.face().u1(), 12f / 64f);
        near(slimeUvs.face().v1(), 28f / 32f);

        // 4. Token-based skip matching: armadillo_head and bear_head must NOT be skipped by "arm"/"ear".
        for (String name : new String[]{"armadillo_head", "bear_head"}) {
            var mesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
            mesh.getRoot().addOrReplaceChild("left_arm",
                    net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(40, 16).addBox(0f, 0f, 0f, 4f, 12f, 4f),
                    net.minecraft.client.model.geom.PartPose.ZERO);
            mesh.getRoot().addOrReplaceChild(name,
                    net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-3f, -3f, -3f, 6f, 6f, 6f),
                    net.minecraft.client.model.geom.PartPose.ZERO);
            var uvs = EntityIconResolver.extractHeadUvs(
                    net.minecraft.client.model.geom.builders.LayerDefinition.create(mesh, 64, 64).bakeRoot());
            check(uvs.face() != null, name + " is not falsely skipped by token filter");
            near(uvs.face().u0(), 6f / 64f);
            near(uvs.face().v0(), 6f / 64f);
            near(uvs.face().u1(), 12f / 64f);
            near(uvs.face().v1(), 12f / 64f);
        }

        // 5. Head-ancestor child cube (/head/cube_r1) beats /body.
        var nestedMesh = new net.minecraft.client.model.geom.builders.MeshDefinition();
        var nestedHead = nestedMesh.getRoot().addOrReplaceChild("head",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create(),
                net.minecraft.client.model.geom.PartPose.ZERO);
        nestedHead.addOrReplaceChild("cube_r1",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 0).addBox(-4f, -8f, -4f, 8f, 8f, 8f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        nestedMesh.getRoot().addOrReplaceChild("body",
                net.minecraft.client.model.geom.builders.CubeListBuilder.create().texOffs(0, 32).addBox(-6f, 0f, -6f, 12f, 16f, 12f),
                net.minecraft.client.model.geom.PartPose.ZERO);
        var nestedUvs = EntityIconResolver.extractHeadUvs(
                net.minecraft.client.model.geom.builders.LayerDefinition.create(nestedMesh, 64, 64).bakeRoot());
        check(nestedUvs.face() != null, "head-ancestor child cube is selected over body");
        near(nestedUvs.face().u0(), 8f / 64f);
        near(nestedUvs.face().v0(), 8f / 64f);
        near(nestedUvs.face().u1(), 16f / 64f);
        near(nestedUvs.face().v1(), 16f / 64f);

        // 6. Real vanilla MC 26.3 mob models extract valid front-face UVs.
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.animal.cow.CowModel.createBodyLayer().bakeRoot()).face() != null,
                "CowModel extracts non-null face UV");
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.animal.cow.BabyCowModel.createBodyLayer().bakeRoot()).face() != null,
                "BabyCowModel extracts non-null face UV");
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.animal.bee.AdultBeeModel.createBodyLayer().bakeRoot()).face() != null,
                "AdultBeeModel extracts non-null face UV");
        check(EntityIconResolver.extractHeadUvs(net.minecraft.client.model.monster.ghast.GhastModel.createBodyLayer().bakeRoot()).face() != null,
                "GhastModel extracts non-null face UV");

        try {
            var dir = java.nio.file.Files.createTempDirectory("ywm-avatar-default");
            try {
                var settings = new moe.liar.yangworldmap.config.MapSettings(dir);
                check(settings.bool("radar.showAvatars", null, "minecraft:overworld"),
                        "radar.showAvatars defaults to true");
            } finally {
                moe.liar.yangworldmap.core.AtomicFiles.deleteTree(dir);
            }
        } catch (java.io.IOException ex) {
            throw new RuntimeException(ex);
        }

    }

}
