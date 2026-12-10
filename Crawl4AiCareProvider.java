import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Provides sourced plant-care summaries through Crawl4AI Cloud. */
final class Crawl4AiCareProvider
{
    private static final URI API_URI =
        URI.create("https://api.crawl4ai.com/tools/answer");
    private static final String API_KEY_ENV = "CRAWL4AI_API_KEY";
    private static final String CARE_SCHEMA = "{\"type\":\"object\","
        + "\"properties\":{\"watering\":{\"type\":\"string\"},"
        + "\"sunlight\":{\"type\":\"string\"},\"soil\":{\"type\":\"string\"},"
        + "\"pruning\":{\"type\":\"string\"},"
        + "\"maintenance\":{\"type\":\"string\"}},"
        + "\"required\":[\"watering\",\"sunlight\",\"soil\","
        + "\"pruning\",\"maintenance\"],\"additionalProperties\":false}";

    private final String apiKey;
    private final HttpClient client;
    private final URI apiUri;
    private final ConcurrentMap<String, Optional<String>> careCache =
        new ConcurrentHashMap<>();

    static Crawl4AiCareProvider fromEnvironment()
    {
        return new Crawl4AiCareProvider(System.getenv(API_KEY_ENV),
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
            API_URI);
    }

    static Crawl4AiCareProvider unconfigured(HttpClient client)
    {
        return new Crawl4AiCareProvider(null, client, API_URI);
    }

    Crawl4AiCareProvider(String apiKey, HttpClient client, URI apiUri)
    {
        if (client == null || apiUri == null)
        {
            throw new IllegalArgumentException("HTTP client and API URI are required");
        }
        this.apiKey = apiKey;
        this.client = client;
        this.apiUri = apiUri;
    }

    boolean isConfigured()
    {
        return apiKey != null && !apiKey.isBlank();
    }

    Optional<String> findCare(String speciesName, String commonName)
    {
        if (speciesName == null || speciesName.isBlank())
        {
            throw new IllegalArgumentException("Species name cannot be null or blank.");
        }
        if (!isConfigured())
        {
            return Optional.empty();
        }

        String cacheKey = normalizeName(speciesName) + "|"
            + normalizeName(commonName == null ? "" : commonName);
        return careCache.computeIfAbsent(cacheKey,
            key -> Optional.ofNullable(fetchCare(speciesName, commonName)));
    }

    private String fetchCare(String speciesName, String commonName)
    {
        HttpRequest request = HttpRequest.newBuilder(apiUri)
            .timeout(Duration.ofSeconds(45))
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(buildRequest(
                speciesName, commonName)))
            .build();

        HttpResponse<String> response;
        try
        {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        }
        catch (InterruptedException exception)
        {
            Thread.currentThread().interrupt();
            throw new ServiceException("Crawl4AI care lookup was interrupted.");
        }
        catch (IOException exception)
        {
            throw new ServiceException("Unable to reach Crawl4AI for care lookup.");
        }

        if (response.statusCode() != 200)
        {
            throw new ServiceException("Crawl4AI care lookup failed (HTTP "
                + response.statusCode() + ").");
        }
        return readCare(response.body());
    }

    private static String buildRequest(String speciesName, String commonName)
    {
        String plantName = commonName == null || commonName.isBlank()
            ? speciesName
            : commonName + " (scientific name: " + speciesName + ")";
        JsonObject body = new JsonObject();
        body.addProperty("q", "Find concise plant-care guidance for "
            + plantName + ". Prioritize university extension, botanical garden, "
            + "or government horticulture sources. Include only care details "
            + "supported by the sources; do not guess. Use an empty string for "
            + "any unsupported category.");
        body.addProperty("deep", true);
        body.add("schema", JsonParser.parseString(CARE_SCHEMA));
        return body.toString();
    }

    private static String readCare(String body)
    {
        JsonObject envelope = parseObject(body, "answer");
        JsonObject data = readObject(envelope, "data", "answer");
        JsonElement answered = data.get("answered");
        if (answered == null || !answered.isJsonPrimitive()
                || !answered.getAsJsonPrimitive().isBoolean())
        {
            throw new ServiceException("Crawl4AI returned invalid answer data.");
        }
        if (!answered.getAsBoolean())
        {
            return null;
        }

        JsonObject answer = readObject(data, "answer", "answer");
        String answerText = readString(answer, "text");
        JsonObject care = parseObject(answerText, "care answer");
        List<String> tips = new ArrayList<>();
        addTip(tips, "Watering", readString(care, "watering"));
        addTip(tips, "Sunlight", readString(care, "sunlight"));
        addTip(tips, "Soil", readString(care, "soil"));
        addTip(tips, "Pruning", readString(care, "pruning"));
        addTip(tips, "Maintenance", readString(care, "maintenance"));
        if (tips.isEmpty())
        {
            return null;
        }

        List<String> sources = readSources(answer.get("sources"));
        if (sources.isEmpty())
        {
            return null;
        }
        return String.join("; ", tips) + " Sources: " + String.join("; ", sources);
    }

    private static List<String> readSources(JsonElement sourcesElement)
    {
        List<String> sources = new ArrayList<>();
        if (sourcesElement == null || !sourcesElement.isJsonArray())
        {
            return sources;
        }
        for (JsonElement element : sourcesElement.getAsJsonArray())
        {
            if (!element.isJsonObject())
            {
                continue;
            }
            JsonObject source = element.getAsJsonObject();
            String title = readString(source, "title");
            String url = readString(source, "url");
            if (isHttpUrl(url))
            {
                sources.add(title.isBlank() ? url : title + " (" + url + ")");
            }
        }
        return sources;
    }

    private static boolean isHttpUrl(String value)
    {
        try
        {
            URI uri = URI.create(value);
            return uri.getHost() != null
                && ("https".equalsIgnoreCase(uri.getScheme())
                    || "http".equalsIgnoreCase(uri.getScheme()));
        }
        catch (IllegalArgumentException exception)
        {
            return false;
        }
    }

    private static JsonObject readObject(JsonObject object, String field,
            String action)
    {
        JsonElement element = object.get(field);
        if (element == null || !element.isJsonObject())
        {
            throw new ServiceException(
                "Crawl4AI returned invalid " + action + " data.");
        }
        return element.getAsJsonObject();
    }

    private static JsonObject parseObject(String body, String action)
    {
        try
        {
            JsonElement parsed = JsonParser.parseString(body);
            if (!parsed.isJsonObject())
            {
                throw new ServiceException(
                    "Crawl4AI returned invalid " + action + " data.");
            }
            return parsed.getAsJsonObject();
        }
        catch (JsonParseException exception)
        {
            throw new ServiceException(
                "Crawl4AI returned invalid " + action + " data.");
        }
    }

    private static String readString(JsonObject object, String field)
    {
        JsonElement element = object.get(field);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive())
        {
            return "";
        }
        return element.getAsString().trim();
    }

    private static void addTip(List<String> tips, String label, String value)
    {
        if (!value.isBlank())
        {
            tips.add(label + ": " + value);
        }
    }

    private static String normalizeName(String value)
    {
        return value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
