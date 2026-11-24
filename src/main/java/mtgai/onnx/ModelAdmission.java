package mtgai.onnx;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import mtgai.encode.CardVocab;
import mtgai.encode.ObservationEncoder;
import mtgai.encode.ObservationProfile;

/** Immutable, local admission policy. Tensor shapes are never evidence of observation compatibility. */
public final class ModelAdmission {
    private final ObservationProfile profile;
    private final String registrySha;
    private final String cardfeatSha;
    private final Set<String> contentCards;

    private ModelAdmission(ObservationProfile profile, String registrySha, String cardfeatSha, Set<String> cards) {
        this.profile = profile;
        this.registrySha = registrySha;
        this.cardfeatSha = cardfeatSha;
        this.contentCards = Set.copyOf(cards);
    }

    public static ModelAdmission pauper10() {
        return new ModelAdmission(ObservationProfile.ENCODER10, null, null, Set.of());
    }

    /** Old callers have no pinned Brawl provenance and therefore cannot admit encoder 11. */
    public static ModelAdmission legacy(int encoder) {
        if (encoder != 10) {
            throw new IllegalStateException("unsupported encoder " + encoder + "; brawl11 requires explicit local provenance");
        }
        return pauper10();
    }

    /** Registry identity is its RAW bytes; content identity is the UNCOMPRESSED MTGCFEAT table. */
    public static ModelAdmission brawl11(Path registry, Path content) throws IOException {
        final byte[] registryBytes = Files.readAllBytes(registry);
        final CardVocab vocab = CardVocab.registry(new String(registryBytes, StandardCharsets.UTF_8).lines().toList());
        final byte[] packed = Files.readAllBytes(content);
        final byte[] raw;
        if (content.toString().endsWith(".gz")) {
            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(packed))) {
                raw = in.readAllBytes();
            }
        } else {
            raw = packed;
        }
        final String registrySha = sha256(registryBytes);
        final Set<String> cards = new HashSet<>();
        try {
            final ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            final byte[] magic = new byte[8];
            b.get(magic);
            if (!Arrays.equals(magic, "MTGCFEAT".getBytes(StandardCharsets.US_ASCII)) || b.getInt() != 1) {
                throw new IllegalStateException("not a format-1 cardfeat table: " + content);
            }
            b.position(44); // cardsfolder SHA is provenance, not the registry identity
            final byte[] vs = new byte[32];
            b.get(vs);
            if (!registrySha.equals(HexFormat.of().formatHex(vs))) {
                throw new IllegalStateException("cardfeat vocab_sha does not match raw registry bytes");
            }
            final int rows = b.getInt();
            final int atoms = b.getInt();
            final int maxAtoms = b.getInt();
            if (rows != vocab.rows() || atoms < 1 || maxAtoms < 1) {
                throw new IllegalStateException("incomplete cardfeat registry coverage");
            }
            for (int id = 0; id < rows; id++) {
                final byte[] name = new byte[Short.toUnsignedInt(b.getShort())];
                b.get(name);
                final String n = new String(name, StandardCharsets.UTF_8);
                final String expected = vocab.name(id);
                if (!n.equals(expected == null ? "" : expected)) {
                    throw new IllegalStateException("cardfeat name differs from registry at id " + id);
                }
                final int count = Short.toUnsignedInt(b.getShort());
                if (count > maxAtoms) {
                    throw new IllegalStateException("cardfeat row exceeds maxAtoms");
                }
                if (!n.isEmpty() && count == 0) {
                    throw new IllegalStateException("missing named cardfeat content for registry id " + id + ": " + n);
                }
                for (int i = 0; i < count; i++) {
                    final int atom = b.getInt();
                    final float value = b.getFloat();
                    if (atom <= 0 || atom >= atoms || !Float.isFinite(value)) {
                        throw new IllegalStateException("invalid cardfeat atom/value");
                    }
                }
                if (!n.isEmpty() && count > 0) {
                    cards.add(n);
                }
            }
            if (b.hasRemaining()) {
                throw new IllegalStateException("trailing cardfeat bytes");
            }
        } catch (java.nio.BufferUnderflowException | IllegalArgumentException e) {
            throw new IllegalStateException("invalid cardfeat table " + content, e);
        }
        return new ModelAdmission(ObservationProfile.ENCODER11, registrySha, sha256(raw), cards);
    }

    public ObservationProfile profile() {
        return profile;
    }

    public String name() {
        return profile.version() == 11 ? "brawl11" : "pauper10";
    }

    public void requireContent(String card) {
        if (profile.version() == 11 && !contentCards.contains(card)) {
            throw new IllegalStateException("brawl11 requires registry/content coverage for " + card);
        }
    }

    public JsonObject caps() {
        final JsonObject c = new JsonObject();
        c.addProperty("objects", profile.objects());
        c.addProperty("library", profile.library());
        c.addProperty("opponent_seen", profile.opponent());
        c.addProperty("history", profile.history());
        c.addProperty("candidates", profile.candidates());
        c.addProperty("oracle", ObservationEncoder.MAX_ORC);
        return c;
    }

    /** Sidecar for the transport row as well as admission; never derived from a model's claim. */
    public void stamp(JsonObject row) {
        row.addProperty("encoder_version", profile.version());
        row.addProperty("observation_profile", name());
        if (profile.version() == 11) {
            row.add("observation_caps", caps());
            row.addProperty("registry_sha256", registrySha);
            row.addProperty("cardfeat_sha256", cardfeatSha);
        }
    }

    /** Validate every sidecar claim before fetching/creating an ORT session, including equal-version reloads. */
    public void validate(JsonObject meta) {
        if (integer(meta, "encoder_version") != profile.version()) {
            throw new IllegalStateException("encoder_version does not match selected " + name());
        }
        if (meta.has("observation_profile") && !string(meta, "observation_profile").equals(name())) {
            throw new IllegalStateException("observation_profile does not match selected " + name());
        }
        if (meta.has("observation_caps") && !caps().equals(meta.get("observation_caps"))) {
            throw new IllegalStateException("observation_caps does not match selected " + name());
        }
        if (profile.version() == 11) {
            final JsonObject expected = new JsonObject();
            stamp(expected);
            for (var e : expected.entrySet()) {
                if (!e.getValue().equals(meta.get(e.getKey()))) {
                    throw new IllegalStateException("missing or inconsistent brawl11 " + e.getKey());
                }
            }
            // Json numeric equality alone permits fractional values rounded by getAsInt; require exact integers.
            final JsonObject c = meta.getAsJsonObject("observation_caps");
            for (var e : caps().entrySet()) {
                if (integer(c, e.getKey()) != e.getValue().getAsInt()) {
                    throw new IllegalStateException("wrong brawl11 cap " + e.getKey());
                }
            }
        }
        integerLong(meta, "version");
        string(meta, "file");
        final String hash = string(meta, "sha256");
        if (!hash.matches("[0-9a-f]{64}")) {
            throw new IllegalStateException("invalid model sha256");
        }
    }

    private static String string(JsonObject o, String key) {
        final JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            throw new IllegalStateException("missing or invalid " + key);
        }
        return e.getAsString();
    }

    private static int integer(JsonObject o, String key) {
        final long n = integerLong(o, key);
        if (n > Integer.MAX_VALUE) {
            throw new IllegalStateException("invalid " + key);
        }
        return (int) n;
    }

    private static long integerLong(JsonObject o, String key) {
        final JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            throw new IllegalStateException("missing or invalid " + key);
        }
        try {
            final long n = e.getAsBigDecimal().longValueExact();
            if (n < 0) {
                throw new ArithmeticException();
            }
            return n;
        } catch (ArithmeticException e1) {
            throw new IllegalStateException("invalid " + key, e1);
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
