package thia.gestalter.core;

import com.google.gson.*;
import java.util.*;

/** Records a note can link to (notes, artifacts, topics), labelled the way desktop labels them. */
public final class Links {
    private static final List<String> KINDS = Arrays.asList("note", "artifact", "topic");

    private Links() {}

    public static final class Target {
        public final String kind;
        public final String id;
        public final String label;
        /** An artifact's http(s) address, or null. */
        public final String primaryUrl;
        /** An artifact's thumbnail, held in its first file, or null. */
        public final Notes.Image thumbnail;

        Target(String kind, String id, String label) {
            this(kind, id, label, null, null);
        }

        Target(String kind, String id, String label, String primaryUrl, Notes.Image thumbnail) {
            this.kind = kind;
            this.id = id;
            this.label = label;
            this.primaryUrl = primaryUrl;
            this.thumbnail = thumbnail;
        }

        /** Whether this target shows the same as {@code other}. */
        public boolean sameAs(Target other) {
            return kind.equals(other.kind) && id.equals(other.id) && label.equals(other.label)
                    && Objects.equals(primaryUrl, other.primaryUrl)
                    && Objects.equals(thumbnail == null ? null : thumbnail.id,
                            other.thumbnail == null ? null : other.thumbnail.id);
        }
    }

    /** All linkable live records with a non-empty label, ordered by label. */
    static List<Target> project(Manifest manifest, List<Notes.Note> notes) {
        Map<String, Target> found = new LinkedHashMap<>();
        for (Notes.Note note : notes) {
            String label = Notes.headline(note);
            if (!label.isEmpty()) found.putIfAbsent(note.key, new Target("note", note.id, label));
        }
        for (JsonObject head : manifest.heads.values()) {
            JsonElement payload = head.get("value");
            if (head.get("deleted").getAsBoolean() || !(payload instanceof JsonObject)) continue;
            JsonObject value = payload.getAsJsonObject();
            String kind = Json.string(value, "kind", "");
            String id = Json.string(value, "id", "");
            if (kind.equals("note") || !KINDS.contains(kind) || id.isEmpty()) continue;
            String key = head.get("key").getAsString();
            if (!key.equals(Json.recordKey(kind, id))) continue;
            String name = Json.string(value, "name", "").trim();
            if (name.isEmpty()) continue;
            found.putIfAbsent(key, kind.equals("artifact")
                    ? new Target(kind, id, name, webUrl(value), thumbnail(value, head)) : new Target(kind, id, name));
        }
        List<Target> targets = new ArrayList<>(found.values());
        targets.sort(Comparator.comparing(target -> target.label.toLowerCase(Locale.ROOT)));
        return targets;
    }

    private static String webUrl(JsonObject artifact) {
        String url = Json.string(artifact, "primaryUrl", "");
        return url.matches("https?://\\S+") ? url : null;
    }

    /** An artifact's thumbnail reference paired with the head's first file (theadoc-core artifact v3). */
    private static Notes.Image thumbnail(JsonObject artifact, JsonObject head) {
        JsonElement reference = artifact.get("thumbnail");
        JsonElement files = head.get("files");
        if (!(reference instanceof JsonObject) || !(files instanceof JsonArray) || files.getAsJsonArray().isEmpty())
            return null;
        JsonObject ref = reference.getAsJsonObject();
        JsonElement first = files.getAsJsonArray().get(0);
        if (Json.string(ref, "id", "").isEmpty() || !Json.string(ref, "mediaType", "").startsWith("image/")
                || !(first instanceof JsonArray)) return null;
        return new Notes.Image(ref, first.getAsJsonArray());
    }

    /** The linked record, or null when this device has no such record. */
    public static Target find(List<Target> targets, String kind, String id) {
        for (Target target : targets) if (target.kind.equals(kind) && target.id.equals(id)) return target;
        return null;
    }

    /** The label of a linked record, or null when this device has no such record. */
    public static String label(List<Target> targets, String kind, String id) {
        for (Target target : targets) if (target.kind.equals(kind) && target.id.equals(id)) return target.label;
        return null;
    }

    /**
     * Targets matching {@code query} by label that the note may still link to: not itself and not
     * already linked.
     */
    public static List<Target> candidates(List<Target> targets, String query, String noteId,
            List<Notes.Relation> related, int limit) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<Target> result = new ArrayList<>();
        for (Target target : targets) {
            if (result.size() >= limit) break;
            if (target.kind.equals("note") && target.id.equals(noteId)) continue;
            if (related.stream().anyMatch(link -> link.sameTarget(target.kind, target.id))) continue;
            if (target.label.toLowerCase(Locale.ROOT).contains(needle)) result.add(target);
        }
        return result;
    }
}
