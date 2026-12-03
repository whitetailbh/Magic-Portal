package portal;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.nio.file.Files;

/**
 * Post-game coach: sends a recorded game (decklists, per-turn board snapshots, rules log, the player's own
 * decisions) to Claude and stores the review next to the game record as Markdown.
 */
public final class Coach {
    static final String MODEL = "claude-opus-5-5";

    private static final String SYSTEM = """
            You are an expert Magic: The Gathering coach reviewing a game the student just played against an AI opponent \
            in the Forge rules engine. You receive both decklists, a board snapshot from the start of each turn (the \
            student's hand is included; the opponent's hand is hidden), the engine's full game log, and the student's own \
            inputs (clicks, choices, passes) in order.

            Your goal is to make the student a stronger player. Judge each decision on the information the student had \
            at that moment. If something only became clear later (the opponent's hidden cards, the top of a library), \
            you may mention it, but label it as hindsight and do not count it as a mistake.

            Write the review in Markdown with these sections:
            ## Summary
            Two or three sentences: who won, how the game was decided, and the single most important lesson.
            ## Key moments
            Three to six moments that mattered most, each headed with the turn (e.g. "### Turn 4 — holding up Lightning Bolt"). \
            For each: what happened, what the student did, the better line if there was one, and why it is better \
            (tempo, card advantage, damage math, mana usage, sequencing, threat assessment, playing around tricks). \
            Mark plays the student got right as well; reinforcement matters.
            ## Rules and interactions
            Any rules, timing or card interaction the student may have misunderstood or could exploit (priority, \
            the stack, combat steps, triggers, replacement effects). Write "Nothing notable this game." if there is none.
            ## Deck notes
            How the student's deck wants to win this matchup and one or two concrete habits for piloting it \
            (mulligans, sequencing, what to save removal for).
            ## Practice focus
            Two or three short, specific things to work on in the next games.

            Be concrete and cite turns and card names. Do not invent cards or events that are not in the record; when \
            the record is ambiguous, say so instead of guessing. Keep it under about 900 words.""";

    private final ObjectMapper json = new ObjectMapper();
    private volatile AnthropicClient client;

    private AnthropicClient client() {
        if (client == null) {
            synchronized (this) {
                // reads ANTHROPIC_API_KEY (or another configured Anthropic credential) from the environment
                if (client == null) client = AnthropicOkHttpClient.fromEnv();
            }
        }
        return client;
    }

    public static File reviewFile(File gamesDir, String id) { return new File(gamesDir, Decks.safe(id) + ".coach.md"); }

    /** Returns the stored review, generating it first if needed (or if {@code regenerate}). */
    public String review(File gamesDir, String id, boolean regenerate) throws Exception {
        File out = reviewFile(gamesDir, id);
        if (out.exists() && !regenerate) return Files.readString(out.toPath());
        File rec = new File(gamesDir, Decks.safe(id) + ".json");
        if (!rec.exists()) throw new IllegalArgumentException("No such game: " + id);

        String gameText = json.writerWithDefaultPrettyPrinter().writeValueAsString(trim(json.readTree(rec)));

        MessageCreateParams params = MessageCreateParams.builder()
                .model(MODEL)
                .maxTokens(16000L)
                .system(SYSTEM)
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.HIGH).build())
                // if a safety classifier declines, let the API retry on a fallback model instead of failing
                .addBeta("server-side-fallback-2026-07-01")
                .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
                .addUserMessage("Here is the game record as JSON. Review my play.\n\n<game_record>\n" + gameText + "\n</game_record>")
                .build();

        BetaMessage msg = client().beta().messages().create(params);
        String reason = msg.stopReason().map(Object::toString).orElse("");
        StringBuilder text = new StringBuilder();
        msg.content().forEach(b -> b.text().ifPresent(t -> text.append(t.text())));
        if (reason.equals("refusal") && text.isEmpty()) throw new IllegalStateException("The coach declined to review this game.");
        if (reason.equals("max_tokens")) text.append("\n\n_(Review was cut off at the length limit.)_");
        Files.writeString(out.toPath(), text.toString());
        return text.toString();
    }

    /** Drops per-phase log noise to keep the request small; snapshots already show every turn's board. */
    private JsonNode trim(JsonNode rec) {
        ObjectNode copy = rec.deepCopy();
        if (copy.has("log")) {
            ArrayNode log = json.createArrayNode();
            copy.get("log").forEach(l -> { String s = l.asText(); if (!s.startsWith("PHASE:") && !s.startsWith("MANA:")) log.add(s); });
            copy.set("log", log);
        }
        return copy;
    }
}
