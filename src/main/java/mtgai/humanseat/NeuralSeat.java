package mtgai.humanseat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonObject;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.player.Player;
import mtgai.controller.PlayerControllerExternal;
import mtgai.controller.SeatStats;
import mtgai.encode.CardVocab;
import mtgai.encode.ObservationEncoder;
import mtgai.match.GameRecord;
import mtgai.match.Watchdog;
import mtgai.onnx.ModelSource;
import mtgai.onnx.OnnxOracle;

/**
 * Human seat: the pinned model + card vocab the {@link LobbyPlayerNeural} seat plays with, loaded once per
 * JVM from {@code -Dmtgai.neural.dir} (default {@code neural}, relative to Forge's working directory), laid out like a
 * worker's model directory: {@code latest.json} ({version, file, sha256, encoder_version}) + {@code policy-NNNNNN.onnx},
 * plus {@code registry.tsv} (the all-cards ids; else {@code cardvocab-v1.txt}) with the archetype deck set next to it
 * ({@value mtgai.encode.ArchetypeClassifier#DECK_SET}/).
 *
 * <p>Each game gets a fresh {@link PlayerControllerExternal} exactly as in self-play (collapsed priority exposure,
 * {@link OnnxOracle}; greedy by default like eval games, {@code -Dmtgai.neural.greedy=false} samples) but with no caps:
 * a human game has no turn / decision / wall limit. {@code -Dmtgai.neural.log=true} prints the seat's policy decisions
 * (except passing priority) and a game-over line on the console. Every game is logged by {@link HumanGameLog} to
 * {@code -Dmtgai.neural.games} (default {@code userdata/mtgai-games}).
 */
public final class NeuralSeat {
    public static final String DIR_PROPERTY = "mtgai.neural.dir";
    public static final String VOCAB_FILE = "cardvocab-v1.txt";
    /** The all-cards (encoder 9) registry; preferred over {@link #VOCAB_FILE} when the directory has it. */
    public static final String REGISTRY_FILE = "registry.tsv";
    /** brawl11 card-feature table, shipped beside {@link #REGISTRY_FILE} in the Brawl seat directory. */
    public static final String CARDFEAT_FILE = "cardfeat.bin.gz";
    /** The brawl11 seat directory for Brawl games (default {@code neural-brawl}); absent = the Default Forge AI. */
    public static final String BRAWL_DIR_PROPERTY = "mtgai.neural.brawl.dir";
    /** Directory for the per-game rows + decision lines; empty = don't write files. */
    public static final String GAMES_PROPERTY = "mtgai.neural.games";
    public static final String GAMES_FILE = "games.jsonl";
    public static final String DECISIONS_FILE = "decisions.jsonl";

    private static NeuralSeat instance;
    private static NeuralSeat brawlInstance;
    /** Policy decisions answered by the model since JVM start (all games; forced single answers excluded). */
    public static final AtomicLong DECISIONS = new AtomicLong();

    private final OnnxOracle.Model model;
    private final CardVocab vocab;
    private final boolean greedy;
    private final boolean log;
    private final Path dir;
    private final String file;
    private final String sha256;
    private final mtgai.encode.ObservationProfile profile;
    private final boolean brawl;

    private NeuralSeat(Path dir, boolean brawl) throws IOException {
        this.dir = dir;
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("no neural model directory " + dir.toAbsolutePath() + " (-D"
                    + (brawl ? BRAWL_DIR_PROPERTY : DIR_PROPERTY) + ")");
        }
        final ModelSource src = new ModelSource.Dir(dir);
        final JsonObject meta = src.latest();
        if (meta == null) {
            throw new IllegalStateException("no latest.json in " + dir.toAbsolutePath());
        }
        requireSupportedProfile(meta, brawl);
        this.brawl = brawl;
        if (brawl) {
            final mtgai.onnx.ModelAdmission admission = mtgai.onnx.ModelAdmission.brawl11(dir.resolve(REGISTRY_FILE),
                    dir.resolve(CARDFEAT_FILE));
            this.model = src.load(meta, admission);
            this.profile = admission.profile();
        } else {
            this.model = src.load(meta, ObservationEncoder.ENCODER_VERSION);
            this.profile = mtgai.encode.ObservationProfile.ENCODER10;
        }
        this.vocab = CardVocab.load(dir.resolve(vocabFile(dir)));
        this.greedy = Boolean.parseBoolean(System.getProperty("mtgai.neural.greedy", "true"));
        this.log = Boolean.getBoolean("mtgai.neural.log");
        this.file = meta.get("file").getAsString();
        this.sha256 = meta.has("sha256") ? meta.get("sha256").getAsString() : null;
        if (!brawl && !System.getProperty(GAMES_PROPERTY, "userdata/mtgai-games").isBlank()) {
            // deliver games a previous run could not send (no-op unless -Dmtgai.neural.upload is set); never blocks
            GameUpload.flushAsync(Path.of(System.getProperty(GAMES_PROPERTY, "userdata/mtgai-games"), "traj"),
                    "package=" + System.getProperty("mtgai.package", "dev") + "; model=v" + model.version() + " " + file
                            + "; encoder=" + ObservationEncoder.ENCODER_VERSION);
        }
        System.out.printf(Locale.ROOT, "[mtg-ai] neural seat: model v%d (%s, sha256 %s), encoder %d, %s, from %s%n",
                model.version(), file, sha256 == null ? "?" : sha256.substring(0, Math.min(12, sha256.length())),
                model.encoder(), greedy ? "greedy" : "sampled", dir.toAbsolutePath());
    }

    /**
     * Each seat directory holds one profile: {@code -Dmtgai.neural.dir} pauper10 (the signed channel), {@code
     * -Dmtgai.neural.brawl.dir} brawl11. A model in the wrong directory is refused. Returns whether the model is brawl11.
     */
    static boolean requireSupportedProfile(JsonObject meta, boolean expectBrawl) {
        final boolean brawl = meta.has("encoder_version") && meta.get("encoder_version").getAsInt() == 11
                || meta.has("observation_profile") && "brawl11".equals(meta.get("observation_profile").getAsString());
        if (brawl && !expectBrawl) {
            throw new IllegalStateException("brawl11 model in the Pauper seat directory (-D" + DIR_PROPERTY
                    + "); it belongs in -D" + BRAWL_DIR_PROPERTY);
        }
        if (!brawl && expectBrawl) {
            throw new IllegalStateException("-D" + BRAWL_DIR_PROPERTY + " holds a model that is not brawl11");
        }
        return brawl;
    }

    /** The card id file of a seat directory: the all-cards registry if shipped (Brawl, commanders), else the v1 vocab. */
    static String vocabFile(Path dir) {
        return Files.isRegularFile(dir.resolve(REGISTRY_FILE)) ? REGISTRY_FILE : VOCAB_FILE;
    }

    /** The JVM's seat data, loaded on first use; throws (with the reason) if the model or vocab cannot be loaded. */
    public static synchronized NeuralSeat get() {
        if (instance == null) {
            try {
                instance = new NeuralSeat(Path.of(System.getProperty(DIR_PROPERTY, "neural")), false);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return instance;
    }

    /** The Brawl seat directory: {@code -Dmtgai.neural.brawl.dir}, default {@code neural-brawl} (beside {@code neural}). */
    static Path brawlDir() {
        return Path.of(System.getProperty(BRAWL_DIR_PROPERTY, "neural-brawl"));
    }

    /** The JVM's brawl11 seat, loaded on the first Brawl game; throws if there is none or it cannot be loaded. */
    public static synchronized NeuralSeat forBrawl() {
        if (brawlInstance == null) {
            try {
                brawlInstance = new NeuralSeat(brawlDir(), true);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return brawlInstance;
    }

    /** Whether this seat plays brawl11 (no human capture, no trajectory upload: the intake is Pauper encoder 10). */
    public boolean brawl() {
        return brawl;
    }

    public long modelVersion() {
        return model.version();
    }

    public Path dir() {
        return dir;
    }

    public String modelFile() {
        return file;
    }

    public String modelSha256() {
        return sha256;
    }

    /** The loaded model's encoder_version (an encoder-9 model on this encoder-10 jar: 9). */
    public int encoderVersion() {
        return model.encoder();
    }

    public boolean greedy() {
        return greedy;
    }

    /** Whether the console shows the seat's decisions ({@code -Dmtgai.neural.log=true}). */
    public boolean log() {
        return log;
    }

    public CardVocab vocab() {
        return vocab;
    }

    /** A fresh policy controller for {@code p} in {@code game} (one per game), as seat {@code seat} (0 or 1). */
    public PlayerControllerExternal controller(Game game, Player p, LobbyPlayer lobby, int seat) {
        try {
            if (!brawl) { // upload consent or -Dmtgai.neural.captureHuman: the human's picks become steps
                HumanSeatCapture.installIfEnabled();
            }
        } catch (LinkageError e) {
            // a forge build without HumanDecisionObserver (older mvn install): the Neural seat plays on, no capture
            System.err.println("[mtgai] human-seat capture unavailable: " + e);
        }
        final OnnxOracle oracle = new OnnxOracle(model, vocab, 0).greedy(greedy);
        oracle.onGameStart(System.nanoTime(), seat); // the seed only drives sampling (-Dmtgai.neural.greedy=false)
        final HumanGameLog gameLog = HumanGameLog.forGame(game, this);
        final GameRecord record = new GameRecord((req, chosen) -> {
            DECISIONS.incrementAndGet();
            if (gameLog != null) {
                gameLog.onDecision(p, req, chosen, oracle.lastOutput());
            }
        });
        if (gameLog != null) {
            gameLog.addRecord(seat, record);
        }
        return new PlayerControllerExternal(game, p, lobby, oracle, seat, PlayerControllerExternal.Exposure.COLLAPSED,
                new Watchdog(0, 0, 0), record, new SeatStats(), // encoder 8 groups: -Dmtgai.control (unset = none)
                mtgai.controller.Control.fromSystemProperty(), profile);
    }
}
