package moe.liar.yangworldmap.storage;

import com.google.gson.*;
import com.google.gson.reflect.TypeToken;
import moe.liar.yangworldmap.core.Waypoint;
import java.io.*;
import java.util.*;

/** Interchange is deliberately separate from persistent storage: imports are previewed first. */
public final class WaypointExchange {
    private WaypointExchange() {}
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<String> COLUMNS = List.of("id","name","dimension","group","icon","note","type","ySource","x","y","z","color","enabled","globalVisible","minimapVisible","worldVisible","beam","processed","createdAt","updatedAt","deletedAt","layer","linkedPortalId");
    public static void exportJson(List<Waypoint> points, Writer out) throws IOException { JsonObject wrapper = new JsonObject(); wrapper.addProperty("version",1); wrapper.add("data", GSON.toJsonTree(points)); out.write(GSON.toJson(wrapper)); }
    public static List<Waypoint> importJson(Reader in) throws IOException {
        try { JsonElement e = JsonParser.parseReader(in); if (e.isJsonObject()) { JsonObject o = e.getAsJsonObject(); if (!o.has("version") || !o.get("version").isJsonPrimitive() || !o.get("version").getAsJsonPrimitive().isNumber() || !"1".equals(o.get("version").getAsString())) throw new IOException("Unsupported interchange version"); e = o.get("data"); } if (e == null || !e.isJsonArray()) throw new IOException("Expected waypoint array"); for (JsonElement item : e.getAsJsonArray()) if (!item.isJsonObject() || !item.getAsJsonObject().has("x") || !item.getAsJsonObject().has("z") || item.getAsJsonObject().get("x").isJsonNull() || item.getAsJsonObject().get("z").isJsonNull()) throw new IOException("Missing waypoint coordinates"); List<Waypoint> result = GSON.fromJson(e, new TypeToken<List<Waypoint>>() {}.getType()); validate(result); return result; }
        catch (JsonParseException | IllegalStateException | NumberFormatException e) { throw new IOException("Invalid waypoint JSON",e); }
    }
    private static void validate(List<Waypoint> points) throws IOException { if (points == null) throw new IOException("Invalid waypoints"); for (Waypoint p : points) WorldDataStore.validateWaypoint(p); }
    public record Preview(List<Waypoint> points, List<Integer> duplicateRows) {}
    public static Preview preview(List<Waypoint> incoming, List<Waypoint> existing) throws IOException { validate(incoming); List<Integer> duplicates = new ArrayList<>(); Set<String> ids = new HashSet<>(), positions = new HashSet<>(); for (Waypoint p : existing) { if (p.id != null) ids.add(p.id); positions.add(key(p)); } for (int i = 0; i < incoming.size(); i++) { Waypoint p = incoming.get(i); if ((p.id != null && ids.contains(p.id)) || positions.contains(key(p))) duplicates.add(i); if (p.id != null) ids.add(p.id); positions.add(key(p)); } return new Preview(List.copyOf(incoming), List.copyOf(duplicates)); }
    private static String key(Waypoint p) { return GSON.toJson(List.of(Objects.toString(p.name,""), Objects.toString(p.dimension,""), p.x, Objects.toString(p.y,""), p.z)); }
    /** Append chosen rows with fresh IDs, preserving existing points. */
    public static void append(Preview preview, Collection<Integer> rows, List<Waypoint> destination) {
        List<Waypoint> selected = new ArrayList<>(); Map<String, String> ids = new HashMap<>(); Set<String> ambiguous = new HashSet<>(), used = new HashSet<>();
        for (Waypoint p : destination) if (p.id != null) used.add(p.id);
        for (int row : rows) {
            Waypoint original = preview.points().get(row);
            Waypoint copy = GSON.fromJson(GSON.toJson(original), Waypoint.class);
            do { copy.id = UUID.randomUUID().toString(); } while (!used.add(copy.id));
            if (original.id != null && !original.id.isBlank() && ids.putIfAbsent(original.id, copy.id) != null) ambiguous.add(original.id);
            selected.add(copy);
        }
        for (Waypoint copy : selected) {
            copy.linkedPortalId = copy.linkedPortalId == null || ambiguous.contains(copy.linkedPortalId) ? null : ids.get(copy.linkedPortalId);
            destination.add(copy);
        }
    }
    public static void exportCsv(List<Waypoint> points, Writer out) throws IOException { writeRow(out,COLUMNS); for (Waypoint p : points) { JsonObject o = GSON.toJsonTree(p).getAsJsonObject(); List<String> values = new ArrayList<>(); for (String c : COLUMNS) values.add(o.has(c) && !o.get(c).isJsonNull() ? o.get(c).getAsString() : ""); writeRow(out,values); } }
    private static void writeRow(Writer out, List<String> values) throws IOException { for (int i=0; i<values.size(); i++) { if (i>0) out.write(','); String s = values.get(i); out.write('"'); out.write(s.replace("\"","\"\"")); out.write('"'); } out.write("\r\n"); }
    public static List<Waypoint> importCsv(Reader in) throws IOException {
        List<List<String>> rows = parseCsv(in); if (rows.isEmpty()) throw new IOException("Missing CSV header"); List<String> header = rows.get(0); if (new HashSet<>(header).size() != header.size() || !header.containsAll(List.of("name","dimension","x","z"))) throw new IOException("Invalid CSV header");
        List<Waypoint> points = new ArrayList<>();
        for (int r=1; r<rows.size(); r++) { List<String> row = rows.get(r); if (row.size() != header.size() || row.get(header.indexOf("x")).isBlank() || row.get(header.indexOf("z")).isBlank()) throw new IOException("Invalid CSV row " + (r+1)); JsonObject o = new JsonObject(); for (int c=0;c<header.size();c++) { String k=header.get(c), v=row.get(c); if (!COLUMNS.contains(k) || v.isEmpty()) continue; try { if (List.of("x","y","z").contains(k)) o.addProperty(k, Double.parseDouble(v)); else if (List.of("color","layer").contains(k)) o.addProperty(k, Integer.parseInt(v)); else if (List.of("createdAt","updatedAt","deletedAt").contains(k)) o.addProperty(k, Long.parseLong(v)); else if (List.of("enabled","globalVisible","minimapVisible","worldVisible","beam","processed").contains(k)) { if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false")) throw new IllegalArgumentException(); o.addProperty(k,Boolean.parseBoolean(v)); } else o.addProperty(k,v); } catch (IllegalArgumentException e) { throw new IOException("Invalid CSV value at row " + (r+1), e); } } try { points.add(GSON.fromJson(o,Waypoint.class)); } catch (JsonParseException e) { throw new IOException("Invalid CSV row " + (r+1),e); } }
        validate(points); return points;
    }
    private static List<List<String>> parseCsv(Reader input) throws IOException {
        PushbackReader in = new PushbackReader(input,1); List<List<String>> rows = new ArrayList<>(); List<String> row = new ArrayList<>(); StringBuilder field = new StringBuilder(); boolean quoted=false, closed=false, started=false; int c;
        while ((c=in.read()) != -1) { char ch=(char)c; if (quoted) { if (ch == '"') { int next=in.read(); if (next == '"') field.append('"'); else { quoted=false; closed=true; if (next != -1) in.unread(next); } } else field.append(ch); }
            else if (ch == '"' && !started && !closed) { quoted=true; started=true; }
            else if (ch == ',' || ch == '\n' || ch == '\r') { row.add(field.toString()); field.setLength(0); started=false; closed=false; if (ch != ',') { if (ch == '\r') { int next=in.read(); if (next != '\n' && next != -1) in.unread(next); } rows.add(row); row=new ArrayList<>(); } }
            else { if (closed || ch == '"') throw new IOException("Invalid CSV quoting"); field.append(ch); started=true; }
        }
        if (quoted) throw new IOException("Unclosed CSV field"); if (started || closed || !row.isEmpty()) { row.add(field.toString()); rows.add(row); } return rows;
    }
}
