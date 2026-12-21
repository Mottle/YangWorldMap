package moe.liar.yangworldmap.terrain;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;

/** Draws optional map overlays (claims, grids, routes/tracks, waypoints) onto exported PNG images. */
final class ExportOverlays {
    private ExportOverlays() { }

    static void render(BufferedImage image, int minX, int minZ, int maxX, int maxZ, TerrainEngine.ExportOptions options) {
        render(image, minX, minZ, maxX, maxZ, 1, options);
    }

    static void render(BufferedImage image, int minX, int minZ, int maxX, int maxZ, int blocksPerPixel, TerrainEngine.ExportOptions options) {
        if (options == null) return;
        boolean hasClaims = !options.claims().isEmpty();
        boolean hasPolylines = !options.polylines().isEmpty();
        boolean hasWaypoints = !options.waypoints().isEmpty();
        if (!options.chunkGrid() && !options.regionGrid() && !hasClaims && !hasPolylines && !hasWaypoints) return;

        int scale = Math.max(1, blocksPerPixel);
        int width = image.getWidth(), height = image.getHeight();
        Graphics2D g = image.createGraphics();
        try {
            g.setClip(0, 0, width, height);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            if (hasClaims) renderClaims(g, width, height, minX, minZ, scale, options);
            if (options.chunkGrid() || options.regionGrid()) renderGrids(g, width, height, minX, minZ, maxX, maxZ, scale, options);
            if (hasPolylines) renderPolylines(g, width, height, minX, minZ, scale, options);
            if (hasWaypoints) renderWaypoints(g, width, height, minX, minZ, scale, options);
        } finally {
            g.dispose();
        }
    }

    private static void renderClaims(Graphics2D g, int width, int height, int minX, int minZ, int scale, TerrainEngine.ExportOptions options) {
        Font font = new Font(Font.SANS_SERIF, Font.BOLD, 10);
        g.setFont(font);
        for (TerrainEngine.ExportArea area : options.claims()) {
            long rawX0 = Math.floorDiv((long) area.minX() - minX, scale), rawZ0 = Math.floorDiv((long) area.minZ() - minZ, scale);
            long rawX1 = Math.floorDiv((long) area.maxX() - minX, scale), rawZ1 = Math.floorDiv((long) area.maxZ() - minZ, scale);
            if (rawX1 < rawX0 || rawZ1 < rawZ0) continue;
            long x0L = Math.max(0L, rawX0), z0L = Math.max(0L, rawZ0);
            long x1L = Math.min((long) width - 1L, rawX1), z1L = Math.min((long) height - 1L, rawZ1);
            if (x1L < x0L || z1L < z0L) continue;
            int x0 = (int) x0L, z0 = (int) z0L, x1 = (int) x1L, z1 = (int) z1L;
            int w = x1 - x0 + 1, h = z1 - z0 + 1;
            int rgb = area.color() & 0xffffff;
            int r = (rgb >> 16) & 255, gr = (rgb >> 8) & 255, b = rgb & 255;

            g.setColor(new Color(r, gr, b, 56));
            g.fillRect(x0, z0, w, h);
            g.setStroke(new BasicStroke(2f));
            g.setColor(new Color(r, gr, b, 215));
            if (rawZ0 >= 0 && rawZ0 < height) g.drawLine(x0, (int) rawZ0, x1, (int) rawZ0);
            if (rawZ1 >= 0 && rawZ1 < height && rawZ1 != rawZ0) g.drawLine(x0, (int) rawZ1, x1, (int) rawZ1);
            if (rawX0 >= 0 && rawX0 < width) g.drawLine((int) rawX0, z0, (int) rawX0, z1);
            if (rawX1 >= 0 && rawX1 < width && rawX1 != rawX0) g.drawLine((int) rawX1, z0, (int) rawX1, z1);

            String label = area.label();
            if (label != null && !label.isBlank() && w >= 24 && h >= 12) {
                g.setClip(x0, z0, w, h);
                g.setColor(new Color(10, 12, 16, 200));
                g.drawString(label, x0 + 5, z0 + 14);
                g.setColor(new Color(255, 255, 255, 240));
                g.drawString(label, x0 + 4, z0 + 13);
                g.setClip(0, 0, width, height);
            }
        }
    }

    private static void renderGrids(Graphics2D g, int width, int height, int minX, int minZ, int maxX, int maxZ, int scale, TerrainEngine.ExportOptions options) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
        if (options.chunkGrid() && 16 / scale >= 2) {
            g.setStroke(new BasicStroke(1f));
            g.setColor(new Color(85, 85, 85, 110));
            drawGridLines(g, width, height, minX, minZ, maxX, maxZ, 16, scale);
        }
        if (options.regionGrid()) {
            g.setStroke(new BasicStroke(2f));
            g.setColor(new Color(255, 255, 255, 175));
            drawGridLines(g, width, height, minX, minZ, maxX, maxZ, 512, scale);
        }
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
    }

    private static void drawGridLines(Graphics2D g, int width, int height, int minX, int minZ, int maxX, int maxZ, int step, int scale) {
        long startX = Math.floorDiv((long) minX + step - 1L, step) * step;
        for (long gx = startX; gx <= maxX; gx += step) {
            int px = (int) ((gx - minX) / scale);
            g.drawLine(px, 0, px, height - 1);
        }
        long startZ = Math.floorDiv((long) minZ + step - 1L, step) * step;
        for (long gz = startZ; gz <= maxZ; gz += step) {
            int pz = (int) ((gz - minZ) / scale);
            g.drawLine(0, pz, width - 1, pz);
        }
    }

    private static void renderPolylines(Graphics2D g, int width, int height, int minX, int minZ, int scale, TerrainEngine.ExportOptions options) {
        double invScale = 1.0 / scale;
        for (TerrainEngine.ExportPolyline line : options.polylines()) {
            var points = line.points();
            if (points.size() < 2) continue;
            Path2D.Double path = new Path2D.Double();
            boolean hasVisible = false;
            boolean open = false;
            for (int i = 1; i < points.size(); i++) {
                double[] a = points.get(i - 1), b = points.get(i);
                double ax = (a[0] - minX) * invScale, az = (a[1] - minZ) * invScale;
                double bx = (b[0] - minX) * invScale, bz = (b[1] - minZ) * invScale;
                boolean near = !(Math.max(ax, bx) < -32 || Math.min(ax, bx) > width + 32
                        || Math.max(az, bz) < -32 || Math.min(az, bz) > height + 32);
                if (!near) {
                    open = false;
                    continue;
                }
                if (!open) {
                    path.moveTo(ax, az);
                    open = true;
                }
                path.lineTo(bx, bz);
                hasVisible = true;
            }
            if (!hasVisible) continue;
            float strokeWidth = Math.max(1f, line.width());
            int rgb = line.color() & 0xffffff;
            g.setStroke(new BasicStroke(strokeWidth + 2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.setColor(new Color(12, 14, 18, 165));
            g.draw(path);
            g.setStroke(new BasicStroke(strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.setColor(new Color((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255, 235));
            g.draw(path);
        }
    }

    private static void renderWaypoints(Graphics2D g, int width, int height, int minX, int minZ, int scale, TerrainEngine.ExportOptions options) {
        double invScale = 1.0 / scale;
        Font font = new Font(Font.SANS_SERIF, Font.BOLD, 11);
        g.setFont(font);
        FontMetrics metrics = null;
        try {
            metrics = g.getFontMetrics(font);
        } catch (RuntimeException ignored) { /* Headless fallback if metrics unavailable. */ }

        for (TerrainEngine.ExportMarker marker : options.waypoints()) {
            double px = (marker.x() - minX) * invScale, pz = (marker.z() - minZ) * invScale;
            if (px < -32 || px > width + 32 || pz < -32 || pz > height + 32) continue;
            int rgb = marker.color() & 0xffffff;

            g.setColor(new Color(12, 14, 18, 220));
            g.fill(new Ellipse2D.Double(px - 5.0, pz - 5.0, 10.0, 10.0));
            g.setColor(new Color((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255, 255));
            g.fill(new Ellipse2D.Double(px - 3.5, pz - 3.5, 7.0, 7.0));
            g.setColor(new Color(255, 255, 255, 220));
            g.fill(new Ellipse2D.Double(px - 1.0, pz - 1.0, 2.0, 2.0));

            String label = marker.label();
            if (label != null && !label.isBlank()) {
                int textW = metrics != null ? metrics.stringWidth(label) : label.length() * 6;
                int textH = metrics != null ? metrics.getHeight() : 12;
                int ascent = metrics != null ? metrics.getAscent() : 10;
                double boxX = px + 7.0;
                if (boxX + textW + 6.0 > width - 2 && px - 7.0 - (textW + 6.0) >= 2) {
                    boxX = px - 7.0 - (textW + 6.0);
                }
                double maxBoxY = Math.max(2.0, height - textH - 2.0);
                double boxY = Math.max(2.0, Math.min(maxBoxY, pz - textH / 2.0));
                g.setColor(new Color(14, 16, 20, 185));
                g.fill(new RoundRectangle2D.Double(boxX, boxY, textW + 6.0, textH + 2.0, 4.0, 4.0));
                g.setColor(new Color(255, 255, 255, 245));
                g.drawString(label, (float) (boxX + 3.0), (float) (boxY + ascent + 1.0));
            }
        }
    }
}
