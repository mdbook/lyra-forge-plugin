package mtgai.humanseat;

import java.util.Set;

import forge.ai.AIOption;
import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameType;
import forge.game.player.Player;
import forge.game.player.PlayerController;

/**
 * Human seat: the lobby player behind the fork's {@code Neural} AI profile. Forge's
 * {@code GamePlayerUtil.createAiPlayer} builds it by name ({@code forge.mtgai.neuralPlayer}) with this
 * (String, Set&lt;AIOption&gt;) constructor, so the desktop GUI seats it wherever it would seat a Forge AI.
 * The model loads in the constructor, so a missing model fails in the lobby (Forge falls back to the Default AI and
 * says why), not mid-game. Every decision the policy does not own goes to the inherited Forge AI with the Default
 * profile, as in self-play. A Brawl game (hosted Constructed+{Brawl} or GameType.Brawl) plays the brawl11 model from
 * {@code -Dmtgai.neural.brawl.dir}; without one (or if it fails to load) that seat is the Default Forge AI.
 */
public class LobbyPlayerNeural extends LobbyPlayerAi {
    public LobbyPlayerNeural(String name, Set<AIOption> options) {
        super(name, null); // no simulation AI option: the fallback AI is the plain Default AI, as in self-play
        setAiProfile("Default");
        NeuralSeat.get();
    }

    @Override
    public Player createIngamePlayer(Game game, int id) {
        final Player p = new Player(getName(), game, id);
        final int seat = id == 0 ? 0 : 1;
        if (!game.getRules().hasAppliedVariant(GameType.Brawl)) {
            p.setFirstController(NeuralSeat.get().controller(game, p, this, seat));
            return p;
        }
        try {
            p.setFirstController(NeuralSeat.forBrawl().controller(game, p, this, seat));
        } catch (RuntimeException e) {
            System.err.println("[mtg-ai] Brawl game, no Brawl model (" + e.getMessage() + "): Neural seat = Default AI");
            p.setFirstController(new PlayerControllerAi(game, p, this));
        }
        return p;
    }

    @Override
    public PlayerController createMindSlaveController(Player master, Player slave) {
        return new PlayerControllerAi(slave.getGame(), slave, this); // as in self-play: control magic = stock AI
    }
}
