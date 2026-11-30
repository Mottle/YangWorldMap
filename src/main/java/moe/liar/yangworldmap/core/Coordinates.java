package moe.liar.yangworldmap.core;
import java.util.Optional;
import java.util.regex.*;

public final class Coordinates {
    private Coordinates() {}
    public record Position(double x, Double y, double z, String dimension) {}
    private static final String NUMBER = "[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)";
    private static final Pattern LABEL = Pattern.compile("(?i)(?<![\\w])([xyz])\\s*[:=]\\s*(" + NUMBER + ")(?![\\w.])");
    private static final Pattern DIM = Pattern.compile("(?i)(?<![\\w])dim(?:ension)?\\s*[:=]\\s*([a-z0-9_.-]+:[a-z0-9_./-]*[a-z0-9_/-])");
    private static final Pattern PLAIN = Pattern.compile("^\\s*(" + NUMBER + ")[ \\t]*[, \\t][ \\t]*(" + NUMBER + ")(?:[ \\t]*[, \\t][ \\t]*(" + NUMBER + "))?\\s*$");
    private static final Pattern CHAT_TRIPLE = Pattern.compile("(?<![\\w.+-])([+-]?\\d{1,8})[ \\t]+([+-]?\\d{1,5})[ \\t]+([+-]?\\d{1,8})(?![\\w.]|[ \\t]+[+-]?\\d)");
    private static final Pattern TRAILING_NUMBER = Pattern.compile("[+-]?\\d[ \\t]+$");
    /** Chat has sender prefixes and prose. Never infer a two-number position from prose. */
    public static Optional<Position> parseChat(String text) {
        if (text == null || text.length() > 4096) return Optional.empty();
        if (LABEL.matcher(text).find()) return parse(text).filter(Coordinates::withinWorld);
        Matcher matcher = CHAT_TRIPLE.matcher(text);
        if (!matcher.find()) return Optional.empty();
        String before = text.substring(0,matcher.start());
        if (TRAILING_NUMBER.matcher(before).find()) return Optional.empty();
        String coordinates = matcher.group();
        // Multiple triples are ambiguous: ask the player to select coordinates explicitly.
        if (matcher.find()) return Optional.empty();
        return parse(coordinates).filter(Coordinates::withinWorld);
    }
    private static boolean withinWorld(Position p) {
        return Math.abs(p.x()) <= 30_000_000 && Math.abs(p.z()) <= 30_000_000 && (p.y() == null || Math.abs(p.y()) <= 2048);
    }
    public static Optional<Position> parse(String text) {
        if (text == null) return Optional.empty();
        try {
            Matcher d = DIM.matcher(text); String dimension = d.find() ? d.group(1).toLowerCase(java.util.Locale.ROOT) : null;
            Matcher m = LABEL.matcher(text); Double x = null, y = null, z = null; int count = 0;
            while (m.find()) {
                double v = Double.parseDouble(m.group(2)); if (!Double.isFinite(v)) return Optional.empty();
                switch (m.group(1).toLowerCase(java.util.Locale.ROOT)) {
                    case "x" -> { if (x != null) return Optional.empty(); x = v; }
                    case "y" -> { if (y != null) return Optional.empty(); y = v; }
                    case "z" -> { if (z != null) return Optional.empty(); z = v; }
                } count++;
            }
            if (count > 0) return x != null && z != null ? Optional.of(new Position(x, y, z, dimension)) : Optional.empty();
            m = PLAIN.matcher(text); if (!m.matches()) return Optional.empty();
            double a = Double.parseDouble(m.group(1)), b = Double.parseDouble(m.group(2));
            Double c = m.group(3) == null ? null : Double.parseDouble(m.group(3));
            if (!Double.isFinite(a) || !Double.isFinite(b) || (c != null && !Double.isFinite(c))) return Optional.empty();
            return Optional.of(c == null ? new Position(a, null, b, null) : new Position(a, b, c, null));
        } catch (NumberFormatException e) { return Optional.empty(); }
    }
}
