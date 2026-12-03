package thia.gestalter.core;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.util.*;

public final class Replica {
    private static final int CHUNK = 262144;
    private final DurableFiles disk;
    private final Path directory;
    private final Olymp.Session session;
    private final byte[] context;
    private State state;
    private volatile boolean rejected;
    private volatile Runnable onChange = () -> {};
    // Relay session, guarded by this.
    private RelaySocket relay;
    private int self;
    private final Map<Integer, Peer> peers = new HashMap<>();
    private String digest;
    private String problem;

    private static final class State {
        final Manifest base;
        final String owner;

        State(Manifest base, String owner) {
            this.base = base;
            this.owner = owner;
        }

        static State read(JsonObject data) {
            return new State(Manifest.read(data.getAsJsonObject("base")), Json.string(data, "owner", null));
        }

        JsonObject json() {
            return Json.object("base", base.json(), "owner", owner);
        }
    }

    public Replica(DurableFiles disk, Path root, Olymp.Session session) throws Exception {
        this.disk = disk;
        this.session = session;
        directory = root.resolve(Crypto.digest(Json.bytes(session.scope())));
        context = Json.bytes(Json.tuple("olymp", 1, session.id, "chunk"));
        Path file = directory.resolve("replica.json");
        state = Files.exists(file) ? State.read(Json.parse(Files.readAllBytes(file)).getAsJsonObject())
                : new State(new Manifest(), null);
        digest = digest(state.base);
    }

    Olymp.Session account() { return session.token == null ? null : session; }

    public synchronized String status() {
        if (session.token == null) return "Local workspace";
        if (rejected) return "Signed out by Olymp";
        if (self == 0) return "Offline";
        if (problem != null) return problem;
        if (peers.isEmpty()) return "No other device online";
        return (synced() ? "In sync with " : "Syncing with ") + peers.size()
                + (peers.size() == 1 ? " device" : " devices");
    }

    /** Runs (on a relay or caller thread) after records or the sync status changed. */
    public void onChange(Runnable listener) { onChange = listener; }
    /** Olymp refused this session's token; only a new sign-in can resume sync. */
    boolean rejected() { return rejected; }

    public synchronized List<Notes.Note> notes() {
        return Notes.project(state.base);
    }

    private void commit(State next) throws IOException {
        disk.write(directory.resolve("replica.json"), Json.bytes(next.json()));
        state = next;
    }

    private Path chunkPath(String id) { return directory.resolve("chunks").resolve(id); }

    private byte[] loadChunk(String id) throws IOException, GeneralSecurityException {
        byte[] encrypted = Files.readAllBytes(chunkPath(id));
        if (!id.equals(Crypto.digest(encrypted))) throw new IOException("Damaged attachment chunk.");
        return encrypted;
    }

    private byte[] readChunk(String id) throws IOException, GeneralSecurityException {
        return Crypto.content(session.key, context, loadChunk(id), false);
    }

    public InputStream image(Notes.Image image) {
        return new InputStream() {
            private final Iterator<JsonElement> ids = image.chunks.iterator();
            private ByteArrayInputStream current = new ByteArrayInputStream(new byte[0]);

            private boolean ready() throws IOException {
                while (current.available() == 0 && ids.hasNext()) {
                    try {
                        current = new ByteArrayInputStream(readChunk(ids.next().getAsString()));
                    } catch (GeneralSecurityException error) {
                        throw new IOException("Image could not be authenticated.", error);
                    }
                }
                return current.available() != 0;
            }

            @Override public int read() throws IOException { return ready() ? current.read() : -1; }

            @Override public int read(byte[] data, int offset, int length) throws IOException {
                if (length == 0) return 0;
                return ready() ? current.read(data, offset, length) : -1;
            }
        };
    }

    private String stageChunk(byte[] plain) throws GeneralSecurityException, IOException {
        byte[] encrypted = Crypto.content(session.key, context, plain, true);
        String id = Crypto.digest(encrypted);
        disk.write(chunkPath(id), encrypted);
        return id;
    }

    private JsonArray stageImage(Notes.NewImage image) throws Exception {
        JsonArray ids = new JsonArray();
        try (InputStream stream = image.source.open()) {
            if (stream == null) throw new IOException("The selected image could not be opened.");
            byte[] chunk = new byte[CHUNK];
            int used = 0;
            int count;
            while ((count = stream.read(chunk, used, chunk.length - used)) != -1) {
                used += count;
                if (used == chunk.length) {
                    ids.add(stageChunk(chunk));
                    used = 0;
                }
            }
            if (used != 0) ids.add(stageChunk(Arrays.copyOf(chunk, used)));
        }
        if (ids.isEmpty()) throw new IOException("The selected image is empty.");
        return ids;
    }

    /** Saves the editor's fields as a new note ({@code prior == null}) or a new version of {@code prior}. */
    public synchronized Notes.Note save(Notes.Note prior, Notes.Fields fields) throws Exception {
        Notes.validate(fields);
        return store(prior, fields);
    }

    /** Quick add: a new note holding only {@code text} and the picked images. */
    public synchronized Notes.Note capture(String text, List<Notes.NewImage> images) throws Exception {
        if (text.trim().isEmpty()) throw new IllegalArgumentException("Write something before saving.");
        return store(null, Notes.Fields.capture(text, images));
    }

    /** Tags the note no-queue, leaving everything else untouched (even if the note has no content). */
    public synchronized Notes.Note excludeFromQueue(Notes.Note note) throws Exception {
        Notes.Fields fields = Notes.Fields.of(note);
        fields.noQueue = true;
        return store(note, fields);
    }

    public synchronized List<Lists.ListOf> lists() {
        return Lists.project(Notes.project(state.base));
    }

    /**
     * Renames a list (its tag on every member, merging into an existing list of that name) and sets
     * the given note titles, keyed by note key. Every member is checked before anything is written.
     */
    public synchronized List<Lists.ListOf> saveList(String tag, String title, Map<String, String> titles)
            throws Exception {
        String renamed = Lists.tag(title);
        Lists.ListOf list = null;
        for (Lists.ListOf candidate : lists()) if (candidate.tag.equals(tag)) list = candidate;
        if (list == null) throw new IllegalStateException("This list no longer exists.");
        if (list.conflict) throw new IllegalStateException("Resolve conflicting versions in this list first.");
        Set<String> members = new HashSet<>();
        for (Notes.Note note : list.notes) {
            requireCurrent(note);
            members.add(note.key);
        }
        if (!members.containsAll(titles.keySet()))
            throw new IllegalStateException("A note left this list. Reopen it before editing.");
        for (Notes.Note note : list.notes) {
            Notes.Fields fields = Notes.Fields.of(note);
            if (!renamed.equals(tag)) {
                fields.tags.replaceAll(item -> item.equals(tag) ? renamed : item);
                int first = fields.tags.indexOf(renamed);
                for (int i = fields.tags.size() - 1; i > first; i--)
                    if (fields.tags.get(i).equals(renamed)) fields.tags.remove(i);
            }
            if (titles.containsKey(note.key)) fields.title = titles.get(note.key);
            if (!fields.equals(Notes.Fields.of(note))) store(note, fields);
        }
        return lists();
    }

    public synchronized List<Links.Target> linkTargets() {
        return Links.project(state.base, Notes.project(state.base));
    }

    private Notes.Note store(Notes.Note prior, Notes.Fields fields) throws Exception {
        requireCurrent(prior);
        String key = prior == null ? null : prior.key;
        JsonObject value;
        if (key == null) {
            String id = UUID.randomUUID().toString();
            key = Json.recordKey("note", id);
            value = Json.object("kind", "note", "id", id);
        } else {
            value = prior.value.deepCopy();
        }
        Notes.apply(value, prior, fields);
        JsonArray files = new JsonArray();
        JsonArray refs = new JsonArray();
        Set<String> checked = new HashSet<>();
        for (Notes.Image image : fields.images) {
            if (prior == null || !prior.images.contains(image)) throw new IllegalArgumentException("Unexpected image.");
            for (JsonElement chunk : image.chunks) {
                String id = chunk.getAsString();
                if (checked.add(id)) readChunk(id);
            }
            refs.add(image.reference);
            files.add(image.chunks);
        }
        for (Notes.NewImage image : fields.added) {
            refs.add(Json.object("id", UUID.randomUUID().toString(), "mediaType", image.mediaType));
            files.add(stageImage(image));
        }
        if (!refs.isEmpty() || prior != null && !prior.images.isEmpty()) value.add("attachments", refs);
        if (prior != null && value.equals(prior.value) && files.equals(prior.files)) return prior;

        JsonObject head = head(key, value, files, false);
        if (prior != null && prior.observed.size() == 1) {
            SortedSet<String> changed = new TreeSet<>(value.keySet());
            changed.addAll(prior.value.keySet());
            changed.removeIf(field -> Objects.equals(value.get(field), prior.value.get(field)));
            head.add("edit", Json.object("from", prior.observed.get(0), "fields", Json.array(changed),
                    "files", !files.equals(prior.files)));
        }
        write(head, prior == null ? Collections.emptyList() : prior.observed);
        return new Notes.Note(key, value, files, Collections.singletonList(head.get("id").getAsString()), false);
    }

    public synchronized void delete(Notes.Note prior) throws IOException {
        requireCurrent(prior);
        write(head(prior.key, JsonNull.INSTANCE, new JsonArray(), true), prior.observed);
    }

    private void requireCurrent(Notes.Note prior) {
        if (state.owner != null) throw new IllegalStateException("This local workspace was moved to an account.");
        if (prior != null && !state.base.heads.keySet().containsAll(prior.observed))
            throw new IllegalStateException("This note changed on another device. Reopen it before editing.");
    }

    private static JsonObject head(String key, JsonElement value, JsonArray files, boolean deleted) {
        return Json.object("key", key, "id", UUID.randomUUID().toString(), "value", value, "files", files,
                "deleted", deleted);
    }

    private void write(JsonObject head, Collection<String> observed) throws IOException {
        commit(new State(state.base.append(head, observed), null));
        changedDigest();
    }

    synchronized boolean adoptable() {
        return !state.base.heads.isEmpty() || state.owner != null;
    }

    // Sign-in serializes adoption with other account operations. The guest binds first so a
    // process interruption cannot copy the same local workspace into another account.
    synchronized void adoptBy(Replica destination) throws Exception {
        String owner = destination.session.scope();
        if (!adoptable()) return;
        if (state.owner != null && !owner.equals(state.owner))
            throw new IllegalStateException("Finish moving these local notes using their original account.");
        if (state.owner == null) commit(new State(state.base, owner));

        synchronized (destination) {
            State existing = destination.state;
            JsonArray heads = new JsonArray();
            Map<String, String> converted = new HashMap<>();
            for (Map.Entry<String, JsonObject> item : state.base.heads.entrySet()) {
                String id = item.getKey();
                if (existing.base.heads.containsKey(id) || existing.base.removed.contains(id)) continue;
                JsonObject head = item.getValue().deepCopy();
                for (JsonElement file : head.getAsJsonArray("files")) {
                    JsonArray chunks = file.getAsJsonArray();
                    for (int i = 0; i < chunks.size(); i++) {
                        String old = chunks.get(i).getAsString();
                        String next = converted.get(old);
                        if (next == null) {
                            next = destination.stageChunk(readChunk(old));
                            converted.put(old, next);
                        }
                        chunks.set(i, new JsonPrimitive(next));
                    }
                }
                heads.add(head);
            }
            Manifest adopted = Manifest.read(Json.object("heads", heads, "removed", Json.array(state.base.removed)));
            Manifest merged = existing.base.merge(adopted);
            if (!merged.equals(existing.base)) {
                destination.commit(new State(merged, null));
                destination.digest = digest(merged);
            }
        }
    }

    // --- Relay sync (Olymp protocol 2.0) -------------------------------------------------------
    // The service only forwards frames between devices of this account that are online together.

    private static final int HAVE = 1, MANIFEST = 2, WANT = 3, BLOB = 4;
    /** Chunks requested from one peer at a time. Keeps the relay's per-device queue short. */
    private static final int WINDOW = 8;

    private static final class Peer {
        final String device;
        String digest;
        String sent;
        Incoming incoming;

        Peer(String device) { this.device = device; }
    }

    private static final class Incoming {
        final Manifest base;
        final Deque<String> queue;
        final Set<String> waiting = new HashSet<>();

        Incoming(Manifest base, Collection<String> missing) {
            this.base = base;
            queue = new ArrayDeque<>(missing);
        }
    }

    private interface Handler { boolean run() throws Exception; }

    /** Identifies a manifest by its immutable operation IDs, as every Olymp client computes it. */
    static String digest(Manifest base) {
        try {
            return Crypto.digest(Json.bytes(Json.array(Arrays.asList(
                    Json.array(base.heads.keySet()), Json.array(base.removed)))));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable.", unavailable);
        }
    }

    private boolean synced() {
        for (Peer peer : peers.values())
            if (!digest.equals(peer.digest) || peer.incoming != null) return false;
        return true;
    }

    public synchronized boolean connected() { return relay != null; }

    /** Connects to the relay unless already connected, signed out or rejected. */
    public void connect(RelaySocket.Connector connector) throws IOException {
        synchronized (this) {
            if (session.token == null || rejected || relay != null) return;
        }
        RelaySocket socket = RelaySocket.connect(connector,
                session.origin.replaceFirst("^http", "ws") + "/v1/relay");
        synchronized (this) {
            if (relay != null) {
                socket.close();
                return;
            }
            relay = socket;
        }
        socket.sendText(Json.object("token", session.token, "account", session.id).toString());
        socket.listen(new RelaySocket.Listener() {
            @Override public void text(String message) {
                handle(socket, () -> receive(Json.parse(Json.bytes(message)).getAsJsonObject()));
            }

            @Override public void binary(byte[] message) { handle(socket, () -> receive(message)); }

            @Override public void closed(int code) {
                synchronized (Replica.this) {
                    if (relay != socket) return;
                    forget();
                    if (code == 4001 || code == 4003) rejected = true;
                    Replica.this.notifyAll();
                }
                onChange.run();
            }
        });
    }

    public void disconnect() {
        RelaySocket socket;
        synchronized (this) {
            socket = relay;
            forget();
            notifyAll();
        }
        if (socket != null) socket.close();
    }

    private void forget() {
        relay = null;
        self = 0;
        peers.clear();
        problem = null;
    }

    /**
     * Waits until this replica holds the same records as every connected device. With no other
     * device online it waits {@code settle} ms for one to appear. False on timeout or disconnect.
     */
    public synchronized boolean awaitSync(long timeout, long settle) throws InterruptedException {
        long start = System.currentTimeMillis();
        while (true) {
            long now = System.currentTimeMillis();
            if (relay == null || rejected) return false;
            if (self != 0 && problem == null && synced() && (!peers.isEmpty() || now - start >= settle))
                return true;
            if (now - start >= timeout) return false;
            wait(Math.max(1, Math.min(timeout, peers.isEmpty() ? settle : timeout) - (now - start)));
        }
    }

    private void handle(RelaySocket socket, Handler work) {
        String before = status();
        boolean changed = false;
        synchronized (this) {
            if (relay != socket) return;
            try {
                changed = work.run();
            } catch (Exception error) {
                problem = "Sync incomplete";
            }
            notifyAll();
        }
        if (changed || !before.equals(status())) onChange.run();
    }

    private boolean receive(JsonObject message) throws Exception {
        String type = message.get("type").getAsString();
        if (type.equals("welcome")) {
            self = message.get("peer").getAsInt();
            problem = null;
            peers.clear();
            for (JsonElement item : message.getAsJsonArray("peers")) {
                JsonObject peer = item.getAsJsonObject();
                peers.put(peer.get("peer").getAsInt(), new Peer(peer.get("device").getAsString()));
            }
            announce(0);
        } else if (type.equals("join")) {
            int id = message.get("peer").getAsInt();
            peers.put(id, new Peer(message.get("device").getAsString()));
            announce(id);
        } else if (type.equals("leave")) {
            peers.remove(message.get("peer").getAsInt());
        }
        return false;
    }

    private boolean receive(byte[] frame) throws Exception {
        if (frame.length < 5) return false;
        int from = java.nio.ByteBuffer.wrap(frame).getInt();
        Peer peer = peers.get(from);
        if (peer == null) return false;
        int type = frame[4];
        byte[] body = Arrays.copyOfRange(frame, 5, frame.length);
        switch (type) {
            case HAVE:
                peer.digest = open(HAVE, body).getAsJsonObject().get("digest").getAsString();
                if (!digest.equals(peer.digest) && !digest.equals(peer.sent)) {
                    peer.sent = digest;
                    sendSealed(from, MANIFEST, state.base.json());
                }
                return false;
            case MANIFEST: {
                Manifest remote = Manifest.read(open(MANIFEST, body).getAsJsonObject());
                Manifest base = peer.incoming == null ? remote : peer.incoming.base.merge(remote);
                List<String> missing = new ArrayList<>();
                for (String id : state.base.merge(base).references()) if (!hasChunk(id)) missing.add(id);
                peer.incoming = new Incoming(base, missing);
                return proceed(from, peer);
            }
            case WANT: {
                Set<String> known = state.base.references();
                for (JsonElement item : open(WANT, body).getAsJsonArray()) {
                    String id = item.getAsString();
                    if (!known.contains(id)) continue;
                    byte[] chunk;
                    try {
                        chunk = loadChunk(id);
                    } catch (IOException missing) {
                        continue;
                    }
                    send(from, BLOB, chunk);
                }
                return false;
            }
            case BLOB: {
                Incoming incoming = peer.incoming;
                String id = Crypto.digest(body);
                if (incoming == null || !incoming.waiting.contains(id)) return false;
                Crypto.content(session.key, context, body, false);
                disk.write(chunkPath(id), body);
                incoming.waiting.remove(id);
                return incoming.waiting.isEmpty() && proceed(from, peer);
            }
            default:
                return false;
        }
    }

    /** Requests the next window of chunks, or merges once every referenced chunk is local. */
    private boolean proceed(int from, Peer peer) throws Exception {
        Incoming incoming = peer.incoming;
        while (!incoming.queue.isEmpty() && hasChunk(incoming.queue.peek())) incoming.queue.poll();
        if (!incoming.queue.isEmpty()) {
            List<String> next = new ArrayList<>();
            while (next.size() < WINDOW && !incoming.queue.isEmpty()) next.add(incoming.queue.poll());
            incoming.waiting.addAll(next);
            sendSealed(from, WANT, Json.array(next));
            return false;
        }
        peer.incoming = null;
        Manifest merged = state.base.merge(incoming.base);
        for (String id : merged.references())
            if (!hasChunk(id)) throw new IOException("Missing attachment chunk.");
        if (merged.equals(state.base)) return false;
        commit(new State(merged, state.owner));
        digest = digest(merged);
        announce(0);
        return true;
    }

    private boolean hasChunk(String id) {
        try {
            loadChunk(id);
            return true;
        } catch (IOException | GeneralSecurityException missing) {
            return false;
        }
    }

    /** Tells peers the current digest and pushes the manifest to peers known to differ. */
    private void announce(int to) throws Exception {
        if (self == 0) return;
        sendSealed(to, HAVE, Json.object("digest", digest));
        for (Map.Entry<Integer, Peer> entry : peers.entrySet()) {
            Peer peer = entry.getValue();
            if (to != 0 && entry.getKey() != to || peer.digest == null || peer.digest.equals(digest)
                    || digest.equals(peer.sent)) continue;
            peer.sent = digest;
            sendSealed(entry.getKey(), MANIFEST, state.base.json());
        }
    }

    private void changedDigest() {
        digest = digest(state.base);
        try {
            announce(0);
        } catch (Exception unavailable) {
            // The relay connection ends; the next connection announces the new digest.
        }
        notifyAll();
    }

    private byte[] peerContext(int type) {
        return Json.bytes(Json.tuple("olymp", 2, session.id, "peer", type));
    }

    private void send(int to, int type, byte[] body) throws IOException {
        if (relay == null) return;
        byte[] frame = new byte[5 + body.length];
        java.nio.ByteBuffer.wrap(frame).putInt(to).put((byte) type).put(body);
        relay.sendBinary(frame);
    }

    private void sendSealed(int to, int type, JsonElement value) throws Exception {
        send(to, type, Crypto.content(session.key, peerContext(type), Json.bytes(value), true));
    }

    private JsonElement open(int type, byte[] body) throws GeneralSecurityException {
        return Json.parse(Crypto.content(session.key, peerContext(type), body, false));
    }
}
