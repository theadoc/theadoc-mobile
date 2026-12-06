package thia.gestalter.core;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import static java.nio.file.StandardOpenOption.READ;

/** One stage of the mobile core against a real Olymp relay, driven by tests/interoperability.mjs. */
public final class MobilePeer {
    private static final byte[] PASSWORD = Json.bytes("a guest learns café 🙂");

    private static final Olymp.Transport HTTP = (origin, path, method, headers, body) -> {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + "/v1/" + path).openConnection();
        try {
            connection.setRequestMethod(method);
            headers.forEach(connection::setRequestProperty);
            if (body != null) {
                connection.setDoOutput(true);
                try (OutputStream out = connection.getOutputStream()) { out.write(body); }
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new Olymp.HttpFailure(status);
            if (status == 204) return new byte[0];
            try (InputStream in = connection.getInputStream()) { return in.readAllBytes(); }
        } finally {
            connection.disconnect();
        }
    };

    private static final Olymp.Transport OFFLINE = (origin, path, method, headers, body) -> {
        throw new IOException("Offline");
    };

    private static final RelaySocket.Connector SOCKETS = (host, port, secure) -> new Socket(host, port);

    /** Drops the connection once this many bytes have arrived, as a lost network would. */
    private static RelaySocket.Connector cutAfter(long limit) {
        return (host, port, secure) -> new Socket(host, port) {
            private InputStream counted;

            @Override public synchronized InputStream getInputStream() throws IOException {
                if (counted == null) {
                    Socket socket = this;
                    counted = new FilterInputStream(super.getInputStream()) {
                        long seen;

                        private void count(long bytes) throws IOException {
                            seen += bytes;
                            if (seen > limit) {
                                socket.close();
                                throw new SocketException("Injected disconnect");
                            }
                        }

                        @Override public int read() throws IOException {
                            int value = super.read();
                            if (value != -1) count(1);
                            return value;
                        }

                        @Override public int read(byte[] data, int offset, int length) throws IOException {
                            int read = super.read(data, offset, length);
                            if (read > 0) count(read);
                            return read;
                        }
                    };
                }
                return counted;
            }
        };
    }

    private static void send(String type, Object value) {
        System.out.println(Json.object(type, value));
        System.out.flush();
    }

    private static void require(boolean okay, String failure) {
        if (!okay) throw new AssertionError(failure);
    }

    private static Notes.Note note(Replica replica, String text) {
        return replica.notes().stream().filter(item -> item.text.equals(text)).findFirst()
                .orElseThrow(() -> new AssertionError("Missing note " + text));
    }

    /** The note as Queue shows it. Queue keeps a shown note, so more than three eligible notes cannot hide it. */
    private static Notes.Note queued(Replica replica, String text) {
        List<String> shown = Collections.singletonList(note(replica, text).key);
        return Notes.queue(replica.notes(), new Random(19), shown, Collections.emptySet()).stream()
                .filter(item -> item.text.equals(text)).findFirst()
                .orElseThrow(() -> new AssertionError("Missing Queue note " + text));
    }

    private static Notes.Note save(Replica replica, String text, boolean exclude, Notes.NewImage... images)
            throws Exception {
        Notes.Fields fields = Notes.Fields.capture(text, Arrays.asList(images));
        fields.noQueue = exclude;
        return replica.save(null, fields);
    }

    private static void imageMatches(Replica replica, Notes.Note note, Path png) throws Exception {
        require(note.images.size() == 1, "Expected one image");
        try (InputStream in = replica.image(note.images.get(0))) {
            require(Arrays.equals(Files.readAllBytes(png), in.readAllBytes()), "Image bytes changed");
        }
    }

    /** Joins the relay and waits until this replica matches the {@code peers} devices online. */
    private static void sync(Replica replica, int peers) throws Exception {
        replica.connect(SOCKETS);
        require(replica.awaitSync(30000, 1500), "Sync did not complete: " + replica.status());
        String expected = peers == 0 ? "No other device online"
                : "In sync with " + peers + (peers == 1 ? " device" : " devices");
        require(replica.status().equals(expected), "Expected " + expected + " but was " + replica.status());
    }

    private static void identities() throws Exception {
        Path vectors = Path.of("vendor/thia-gestalts/examples/v1/identity.json");
        JsonObject data = Json.parse(Files.readAllBytes(vectors)).getAsJsonObject();
        for (String group : Arrays.asList("equal", "distinct"))
            for (JsonElement pair : data.getAsJsonArray(group)) {
                String left = key(pair.getAsJsonArray().get(0).getAsJsonObject());
                String right = key(pair.getAsJsonArray().get(1).getAsJsonObject());
                require(left.equals(right) == group.equals("equal"), "Typed record identity mismatch");
            }
        require(Json.recordKey("x", "😀 \"\\\n").equals("gestalt/[\"x\",\"😀 \\\"\\\\\\n\"]"),
                "ECMAScript key escaping mismatch");
    }

    private static String key(JsonObject obj) {
        return Json.recordKey(obj.get("kind").getAsString(), obj.get("id").getAsString());
    }

    private static void waitFor(java.util.function.BooleanSupplier condition, String what) throws Exception {
        for (int i = 0; i < 300 && !condition.getAsBoolean(); i++) Thread.sleep(50);
        require(condition.getAsBoolean(), "Timed out waiting for " + what);
    }

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[1]);
        Path png = Path.of(args[2]);
        String origin = args[3];
        Path vault = directory.resolve("host-profile.json");
        DurableFiles disk = new DurableFiles(path -> {
            try (FileChannel channel = FileChannel.open(path, READ)) { channel.force(true); }
        });
        Profile profile = new Profile(new Profile.Vault() {
            public byte[] read() throws IOException { return Files.exists(vault) ? Files.readAllBytes(vault) : null; }
            public void write(byte[] data) throws IOException { disk.write(vault, data); }
        }, disk, directory.resolve("replicas"));
        Replica replica = profile.replica();
        Notes.NewImage picture = new Notes.NewImage("image/png", () -> Files.newInputStream(png));

        switch (args[0]) {
            case "enroll": {
                identities();
                save(replica, "Guest capture", true, picture);
                profile.signIn(HTTP, origin, "Mobile.E2E", PASSWORD, true, true, "theadoc-mobile host");
                sync(profile.replica(), 0);
                require(profile.auth() == Profile.Auth.ACTIVE, "Sign-in did not activate the account");
                try {
                    profile.signIn(OFFLINE, origin, "mobile.e2e", PASSWORD, false, false, "Duplicate");
                    throw new AssertionError("A live session accepted another sign-in");
                } catch (IllegalStateException expected) { /* No extra Olymp session is minted. */ }
                save(profile.replica(), "Kept through expiry", false);
                // Revoking this session ends the relay connection and pauses sync until the next sign-in.
                Olymp.Session session = profile.account();
                Olymp.Device self = Olymp.devices(HTTP, session).stream().filter(d -> d.current).findFirst()
                        .orElseThrow(() -> new AssertionError("The device list lacks this session"));
                require(self.online && self.label.equals("theadoc-mobile host"), "The device list is wrong");
                Olymp.revoke(HTTP, session, self.id);
                waitFor(() -> profile.auth() == Profile.Auth.REJECTED, "the revoked session to be rejected");
                require(profile.replica().status().equals("Signed out by Olymp"), "Rejection was not shown");
                profile.signIn(HTTP, origin, "mobile.e2e", PASSWORD, false, false, "theadoc-mobile renewed");
                require(profile.auth() == Profile.Auth.ACTIVE, "Signing in again did not resume the session");
                sync(profile.replica(), 0);
                note(profile.replica(), "Kept through expiry");
                imageMatches(profile.replica(), note(profile.replica(), "Guest capture"), png);
                send("result", profile.replica().status());
                break;
            }
            case "offline": {
                Notes.Note captured = save(replica, "Capture offline 🖼", false, picture);
                save(replica, "Disposable Queue note", false);
                imageMatches(replica, captured, png);
                require(replica.status().equals("Offline"), "Expected an offline status");
                send("result", captured.key);
                Thread.sleep(Long.MAX_VALUE);
                break;
            }
            case "restart":
                imageMatches(replica, note(replica, "Capture offline 🖼"), png);
                require(Notes.queue(replica.notes(), new Random(19)).stream().noneMatch(n -> n.noQueue),
                        "Opted-out note appeared in Queue");
                send("result", "Offline record and image reopened");
                break;
            case "interrupted": {
                // The connection drops while desktop's attachment chunks arrive. The incoming
                // records stay invisible until every chunk they reference is stored.
                replica.connect(cutAfter(150000));
                waitFor(() -> !replica.connected(), "the injected disconnect");
                require(replica.status().equals("Offline"), "Interrupted transfer reported " + replica.status());
                require(replica.notes().stream().noneMatch(n -> n.text.equals("Desktop note")),
                        "A partially received manifest became visible");
                imageMatches(replica, note(replica, "Capture offline 🖼"), png);
                send("result", replica.status());
                break;
            }
            case "sync": {
                sync(replica, 1);
                note(replica, "Desktop note");
                Links.Target artifact = Links.find(replica.linkTargets(), "artifact", "name:637572766520736b65746368626f6f6b");
                require(artifact != null && "https://example.org/curves".equals(artifact.primaryUrl)
                        && artifact.thumbnail != null, "Artifact address or thumbnail was not projected");
                try (InputStream in = replica.image(artifact.thumbnail)) {
                    require(Arrays.equals(Files.readAllBytes(png), in.readAllBytes()), "Thumbnail bytes changed");
                }
                send("result", replica.status());
                break;
            }
            case "queue-crud": {
                Notes.Note original = queued(replica, "Desktop note");
                Notes.Fields edit = Notes.Fields.of(original);
                edit.text = "Updated from Queue";
                edit.noQueue = true;
                require(edit.related.size() == 1, "Desktop link was not projected");
                edit.related.set(0, edit.related.get(0).withRelation("cited in"));
                Notes.Note changed = replica.save(original, edit);
                require(changed.title.equals("Desktop title") && changed.tags.equals(Arrays.asList("desktop-tag")),
                        "Editing dropped desktop fields");
                replica.delete(queued(replica, "Disposable Queue note"));
                require(Notes.queue(replica.notes(), new Random(19)).stream()
                        .noneMatch(n -> n.key.equals(changed.key) || n.text.equals("Disposable Queue note")),
                        "Queue did not honor an edit or deletion");
                sync(replica, 1);
                send("result", replica.status());
                break;
            }
            case "serve":
                // Stays online until a fresh device has copied everything, including records it never shows.
                replica.connect(SOCKETS);
                waitFor(() -> replica.status().startsWith("Syncing with") || replica.status().startsWith("In sync"),
                        "another device");
                require(replica.awaitSync(30000, 0), "The fresh device did not finish: " + replica.status());
                send("result", replica.status());
                break;
            case "switch":
                profile.signOut(OFFLINE);
                require(profile.account() == null && profile.replica().notes().isEmpty(), "Sign-out exposed account data");
                profile.signIn(HTTP, origin, "other", PASSWORD, true, true, "Other Android");
                sync(profile.replica(), 0);
                require(profile.replica().notes().isEmpty(), "New account inherited records");
                profile.deleteAccount(HTTP);
                require(profile.account() == null, "Deleting the account kept it signed in");
                try {
                    profile.signIn(HTTP, origin, "other", PASSWORD, false, false, "Other Android");
                    throw new AssertionError("A deleted account could still sign in");
                } catch (java.security.GeneralSecurityException expected) {
                    // Olymp answers unknown logins like wrong passwords, so names cannot be probed.
                }
                profile.signIn(HTTP, origin, "mobile.e2e", PASSWORD, false, true, "theadoc-mobile reopened");
                imageMatches(profile.replica(), note(profile.replica(), "Capture offline 🖼"), png);
                sync(profile.replica(), 0);
                send("result", profile.replica().status());
                break;
            case "move-origin": {
                String accountId = profile.account().id;
                profile.signOut(OFFLINE);
                save(profile.replica(), "Keep in local workspace", false);
                profile.signIn(HTTP, origin, "mobile.e2e", PASSWORD, false, false, "theadoc-mobile moved");
                require(profile.account().id.equals(accountId) && profile.account().origin.equals(origin),
                        "The existing Olymp account did not reopen at the new origin");
                require(profile.replica().notes().isEmpty(), "The new origin reused the old local replica");
                sync(profile.replica(), 1);
                imageMatches(profile.replica(), note(profile.replica(), "Capture offline 🖼"), png);
                require(profile.replica().notes().stream().noneMatch(n -> n.text.equals("Keep in local workspace")),
                        "Guest note synced despite guest inclusion being disabled");
                profile.signOut(HTTP);
                note(profile.replica(), "Keep in local workspace");
                send("result", "Account, notes, and attachment reopened at the new origin");
                break;
            }
            default: throw new IllegalArgumentException(args[0]);
        }
        System.exit(0);
    }
}
