package in.apnidukan.salon.service;

import in.apnidukan.common.http.WholeAnswer;
import in.apnidukan.salon.domain.CardFacts;
import in.apnidukan.salon.domain.CardFacts.Level;
import in.apnidukan.salon.domain.CardFacts.Name;
import in.apnidukan.salon.domain.CardFacts.Part;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Asks Anthropic's Messages API about a card, in the same way as the licence check (AnthropicLicenceReader): the picture as
 * an image block, then the words, and an answer in a fixed JSON shape (structured outputs). What is sent is the picture, the
 * words, and what we ask, nothing else: not the salon's name, not the owner's, no number, no id. The question and the shape
 * are files (resources/card-check), so the measuring script asks exactly the same.
 *
 * The words go as a JSON string, so nothing in them can look like the end of them. The key travels only in a header; logs
 * carry the HTTP status or the exception's class, never the picture, the words or the answer.
 */
final class AnthropicCardChecker implements CardChecker {

    private static final Logger log = LoggerFactory.getLogger(AnthropicCardChecker.class);
    static final URI ANTHROPIC = URI.create("https://api.anthropic.com/v1/messages");
    static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(60);
    /** With room for thinking before the answer. */
    static final int MAX_TOKENS = 3_000;
    private static final int TEXT_MAX = 600;
    private static final int NAMES_MAX = 20;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern ACCOUNT = Pattern.compile("\\b(credits?|billing|plans?|spend limits?)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final String SYSTEM = resource("system.txt").strip();
    private static final JsonNode PICTURE = JSON.readTree(resource("picture.json"));
    private static final JsonNode WORDS = JSON.readTree(resource("words.json"));
    private static final JsonNode WORK_PHOTO = JSON.readTree(resource("work-photo.json"));
    private static final String CHILD = "clearlyChild";

    /** @param effort what to ask of the model's effort; blank: nothing */
    record Model(String name, String effort) {
    }

    private final String key;
    private final Model first;
    private final Model second;
    private final URI endpoint;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    AnthropicCardChecker(String key, Model first, Model second, URI endpoint, Duration timeout) {
        this.key = key;
        this.first = first;
        this.second = second;
        this.endpoint = endpoint;
        this.timeout = timeout;
    }

    @Override
    public Report check(boolean bigger, byte[] picture, String words) {
        return ask(bigger, picture, words, false);
    }

    @Override
    public Report checkWork(boolean bigger, byte[] picture) {
        return ask(bigger, picture, null, true);
    }

    private Report ask(boolean bigger, byte[] picture, String words, boolean work) {
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("content-type", "application/json")
                .header("x-api-key", key)
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(body(bigger ? second : first, picture, words, work),
                        StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> answer;
        try {
            answer = WholeAnswer.of(http, request, timeout.plus(WholeAnswer.LONGER));
        } catch (IOException e) {
            log.warn("Card check failed: {}", e.getClass().getSimpleName());
            throw new NoAnswerException("no answer", null, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoAnswerException("interrupted", null, true);
        }
        int status = answer.statusCode();
        if (status != 200) {
            throw refused(status, answer);
        }
        return read(answer.body(), picture != null, words != null);
    }

    private static RuntimeException refused(int status, HttpResponse<String> answer) {
        if (status == 402 || (status == 400 || status == 413) && aboutTheAccount(answer.body())
                || status == 429 && answer.headers().firstValue("retry-after").isEmpty()) {
            log.error("Card check refused for the account (credit, billing or spend limit): HTTP {}", status);
            return new NoAnswerException("account", Problem.CREDIT, false);
        }
        if (status == 400 || status == 413) {
            log.warn("Card check: the question was refused: HTTP {}", status);
            return new UnusableException("HTTP " + status, 0, 0);
        }
        if (status == 401 || status == 403 || status == 404) {
            log.error("Card check is misconfigured (CARD_CHECK_AI_KEY, CARD_CHECK_FIRST_MODEL, CARD_CHECK_SECOND_MODEL): "
                    + "HTTP {}", status);
            return new NoAnswerException("HTTP " + status, status == 404 ? Problem.MODEL : Problem.KEY, false);
        }
        log.warn("Card check failed: HTTP {}", status);
        return new NoAnswerException("HTTP " + status, null, false);
    }

    private static boolean aboutTheAccount(String body) {
        try {
            return ACCOUNT.matcher(JSON.readTree(body).path("error").path("message").asString("")).find();
        } catch (JacksonException e) {
            return false;
        }
    }

    String body(Model model, byte[] picture, String words, boolean work) {
        ObjectNode root = JSON.createObjectNode();
        root.put("model", model.name());
        root.put("max_tokens", MAX_TOKENS);
        root.put("system", SYSTEM);
        ObjectNode output = root.putObject("output_config");
        if (!model.effort().isBlank()) {
            output.put("effort", model.effort());
        }
        output.putObject("format").put("type", "json_schema").set("schema", schema(picture != null, words != null, work));
        ArrayNode content = root.putArray("messages").addObject().put("role", "user").putArray("content");
        if (picture != null) {
            content.addObject().put("type", "image").putObject("source").put("type", "base64")
                    .put("media_type", "image/jpeg").put("data", Base64.getEncoder().encodeToString(picture));
        }
        String ask = picture == null ? "Look at the words on this card." : words == null ? "Look at this card's picture."
                : "Look at this card's picture, and at the words that go with it.";
        content.addObject().put("type", "text").put("text", words == null ? ask
                : ask + "\nThe words, as a JSON string: " + JSON.writeValueAsString(words));
        return root.toString();
    }

    private static ObjectNode schema(boolean picture, boolean words, boolean work) {
        ObjectNode schema = JSON.createObjectNode();
        schema.put("type", "object");
        ObjectNode parts = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");
        if (picture) {
            parts.set("picture", PICTURE);
            required.add("picture");
        }
        if (words) {
            parts.set("words", WORDS);
            required.add("words");
        }
        if (work) {
            parts.set(CHILD, WORK_PHOTO);
            required.add(CHILD);
        }
        schema.put("additionalProperties", false);
        return schema;
    }

    static Report read(String answer, boolean picture, boolean words) {
        JsonNode root;
        try {
            root = JSON.readTree(answer);
        } catch (JacksonException e) {
            throw new UnusableException("not JSON", 0, 0);
        }
        JsonNode usage = root.path("usage");
        long in = usage.path("input_tokens").asLong(0) + usage.path("cache_creation_input_tokens").asLong(0)
                + usage.path("cache_read_input_tokens").asLong(0);
        long out = usage.path("output_tokens").asLong(0);
        String stop = root.path("stop_reason").asString("");
        if ("refusal".equals(stop) || "max_tokens".equals(stop)) {
            throw new UnusableException("stopped early: " + stop, in, out, "refusal".equals(stop));
        }
        for (JsonNode block : root.path("content")) {
            if ("text".equals(block.path("type").asString(""))) {
                JsonNode said;
                try {
                    said = JSON.readTree(block.path("text").asString(""));
                } catch (JacksonException e) {
                    throw new UnusableException("the text isn't JSON", in, out);
                }
                if (picture && !said.path("picture").isObject() || words && !said.path("words").isObject()) {
                    throw new UnusableException("a part is missing", in, out);
                }
                return new Report(new CardFacts(picture ? part(said.path("picture"), CardPart.PICTURE) : null,
                        words ? part(said.path("words"), CardPart.WORDS) : null,
                        level(said, CHILD) == Level.YES), in, out);   // only a plain yes: a person looks then
            }
        }
        throw new UnusableException("no answer in it", in, out);
    }

    private static Part part(JsonNode said, CardPart part) {
        Map<CardRefusal, Level> found = new EnumMap<>(CardRefusal.class);
        CardRefusal.asked(part).forEach(r -> found.put(r, level(said, r.field())));
        List<Name> names = new ArrayList<>();
        for (JsonNode n : said.path("salons")) {
            if (names.size() < NAMES_MAX) {
                names.add(new Name(text(n, "written"), text(n, "english")));
            }
        }
        boolean picture = part == CardPart.PICTURE;
        return new Part(found, picture ? level(said, "sexualChild") : Level.NO,
                picture ? level(said, "madeWithAi") : Level.NO, level(said, "speaksToChecker"), names,
                picture ? text(said, "text") : "");
    }

    /** Anything but a plain "no" or "yes" is "maybe": nothing passes because an answer was odd. */
    private static Level level(JsonNode said, String field) {
        return switch (said.path(field).asString("")) {
            case "no" -> Level.NO;
            case "yes" -> Level.YES;
            default -> Level.MAYBE;
        };
    }

    private static String text(JsonNode said, String field) {
        String s = said.path(field).asString("").strip();
        return s.length() > TEXT_MAX ? s.substring(0, TEXT_MAX) : s;
    }

    private static String resource(String name) {
        try (InputStream in = AnthropicCardChecker.class.getResourceAsStream("/card-check/" + name)) {
            if (in == null) {
                throw new IllegalStateException("missing: card-check/" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
