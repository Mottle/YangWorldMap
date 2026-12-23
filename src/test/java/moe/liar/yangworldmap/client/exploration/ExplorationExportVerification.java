package moe.liar.yangworldmap.client.exploration;

public final class ExplorationExportVerification {
    public static void run() throws Exception {
        var region = ExplorationExport.region("-4", "0", "4", "7", " 3 ");
        if (region.scale() != 4 || region.width() != 3 || region.height() != 2) {
            throw new AssertionError("Expected inclusive bounds and normalized scale");
        }
        ExplorationExport.region("0", "0", "7999", "7999", "1");
        for (String scale : new String[]{null, "", "x", "0", "-2"}) {
            invalid("invalid_scale", "0", "0", "1", "1", scale);
        }
        invalid("invalid_bounds", "1", "1", "0", "0", "1");
        invalid("invalid_bounds", null, "1", "0", "0", "1");
        invalid("too_large", "0", "0", "8000", "7999", "1");
        invalid("too_large", "-2147483648", "-2147483648", "2147483647", "2147483647", "1");
    }

    private static void invalid(String reason, String x0, String z0, String x1, String z1, String scale) {
        try {
            ExplorationExport.region(x0, z0, x1, z1, scale);
            throw new AssertionError("Expected " + reason);
        } catch (ExplorationExport.InvalidRegion ex) {
            if (!reason.equals(ex.getMessage())) throw new AssertionError(reason, ex);
        }
    }
}
