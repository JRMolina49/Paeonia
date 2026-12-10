import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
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

/**
 * Adds community-sourced Open Plantbook care information to local catalog data.
 */
public final class OpenPlantbookCatalog implements PlantCatalog
{
    private static final URI API_BASE = URI.create("https://open.plantbook.io/");
    private static final String CLIENT_ID_ENV = "OPENPLANTBOOK_CLIENT_ID";
    private static final String CLIENT_SECRET_ENV = "OPENPLANTBOOK_CLIENT_SECRET";

    private final PlantCatalog localCatalog;
    private final String clientId;
    private final String clientSecret;
    private final HttpClient client;
    private final URI apiBase;
    private final Crawl4AiCareProvider crawl4AiCareProvider;
    private final ConcurrentMap<String, Optional<String>> careCache =
        new ConcurrentHashMap<>();
    private String accessToken;
    private long tokenExpiresAtMillis;

    public static OpenPlantbookCatalog fromEnvironment(PlantCatalog localCatalog)
    {
        return new OpenPlantbookCatalog(localCatalog,
            System.getenv(CLIENT_ID_ENV), System.getenv(CLIENT_SECRET_ENV));
    }

    public OpenPlantbookCatalog(PlantCatalog localCatalog, String clientId,
            String clientSecret)
    {
        this(localCatalog, clientId, clientSecret,
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
            API_BASE, Crawl4AiCareProvider.fromEnvironment());
    }

    OpenPlantbookCatalog(PlantCatalog localCatalog, String clientId,
            String clientSecret, HttpClient client, URI apiBase)
    {
        this(localCatalog, clientId, clientSecret, client, apiBase,
            Crawl4AiCareProvider.unconfigured(client));
    }

    OpenPlantbookCatalog(PlantCatalog localCatalog, String clientId,
            String clientSecret, HttpClient client, URI apiBase,
            Crawl4AiCareProvider crawl4AiCareProvider)
    {
        if (localCatalog == null || client == null || apiBase == null
                || crawl4AiCareProvider == null)
        {
            throw new IllegalArgumentException(
                "Local catalog, HTTP client, API base, and care provider are required");
        }
        this.localCatalog = localCatalog;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.client = client;
        this.apiBase = apiBase;
        this.crawl4AiCareProvider = crawl4AiCareProvider;
    }

    @Override
    public CatalogResult lookup(String speciesId)
    {
        return lookup(speciesId, "");
    }

    @Override
    public CatalogResult lookup(String speciesId, String commonName)
    {
        if (speciesId == null || speciesId.isBlank())
        {
            throw new IllegalArgumentException("Species ID cannot be null or blank.");
        }

        CatalogResult local = localCatalog.lookup(speciesId);
        if (local == null)
        {
            throw new IllegalStateException("Local catalog returned a null result");
        }

        String configurationMessage = configurationMessage();
        if (!configurationMessage.isBlank())
        {
            return withCrawl4AiFallback(
                speciesId, commonName, configurationMessage, local);
        }

        try
        {
            String cacheKey = normalizeName(speciesId);
            Optional<String> remoteCare = careCache.computeIfAbsent(cacheKey,
                key -> Optional.ofNullable(fetchCare(speciesId)));
            if (remoteCare.isPresent())
            {
                return new CatalogResult(remoteCare.get(), local.getListings());
            }
            return withCrawl4AiFallback(speciesId, commonName,
                "No care information for this species is currently available "
                    + "in Open Plantbook.", local);
        }
        catch (ServiceException exception)
        {
            if (exception.getStatusCode() == 429)
            {
                return withCrawl4AiFallback(
                    speciesId, commonName, exception.getMessage(), local);
            }
            return withLocalCare(exception.getMessage(), local);
        }
    }

    private CatalogResult withCrawl4AiFallback(String speciesId, String commonName,
            String previousMessage, CatalogResult local)
    {
        if (!crawl4AiCareProvider.isConfigured())
        {
            return withLocalCare(previousMessage
                + " Web-care fallback is not configured. Set CRAWL4AI_API_KEY.",
                local);
        }

        try
        {
            Optional<String> webCare =
                crawl4AiCareProvider.findCare(speciesId, commonName);
            if (webCare.isPresent())
            {
                return new CatalogResult(webCare.get(), local.getListings());
            }
            return withLocalCare(previousMessage
                + " No sourced care tips were found by the web fallback.", local);
        }
        catch (ServiceException exception)
        {
            return withLocalCare(previousMessage + " "
                + exception.getMessage(), local);
        }
    }

    private String fetchCare(String speciesId)
    {
        String token = getAccessToken();
        String searchPath = "/api/v1/plant/search?alias="
            + encodeQuery(speciesId) + "&userplant=false&limit=200";
        JsonObject search = getJson(searchPath, token, "plant search");
        JsonElement resultsElement = search.get("results");
        if (resultsElement == null || !resultsElement.isJsonArray())
        {
            throw new ServiceException(
                "Open Plantbook returned invalid plant search data.");
        }

        String pid = findExactPid(resultsElement.getAsJsonArray(), speciesId);
        if (pid == null)
        {
            return null;
        }

        String detailPath = "/api/v1/plant/detail/"
            + encodePathSegment(pid) + "/?include=care";
        JsonObject details = getJson(detailPath, token, "care lookup");
        return formatCare(details);
    }

    private synchronized String getAccessToken()
    {
        long now = System.currentTimeMillis();
        if (accessToken != null && now < tokenExpiresAtMillis)
        {
            return accessToken;
        }

        String form = "grant_type=client_credentials"
            + "&client_id=" + encodeQuery(clientId)
            + "&client_secret=" + encodeQuery(clientSecret);
        HttpRequest request = HttpRequest.newBuilder(apiBase.resolve("/api/v1/token/"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build();

        JsonObject response = parseObject(send(request, "authentication"),
            "authentication");
        String token = readString(response, "access_token");
        JsonElement expiresElement = response.get("expires_in");
        if (token.isBlank() || expiresElement == null
                || !expiresElement.isJsonPrimitive()
                || !expiresElement.getAsJsonPrimitive().isNumber())
        {
            throw new ServiceException(
                "Open Plantbook returned invalid authentication data.");
        }

        long expiresIn;
        try
        {
            expiresIn = expiresElement.getAsLong();
        }
        catch (NumberFormatException | UnsupportedOperationException exception)
        {
            throw new ServiceException(
                "Open Plantbook returned invalid authentication data.");
        }
        if (expiresIn <= 0)
        {
            throw new ServiceException(
                "Open Plantbook returned invalid authentication data.");
        }

        accessToken = token;
        tokenExpiresAtMillis = System.currentTimeMillis()
            + Math.max(0, expiresIn - 60) * 1000;
        return accessToken;
    }

    private JsonObject getJson(String path, String token, String action)
    {
        HttpRequest request = HttpRequest.newBuilder(apiBase.resolve(path))
            .timeout(Duration.ofSeconds(10))
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();
        return parseObject(send(request, action), action);
    }

    private String send(HttpRequest request, String action)
    {
        HttpResponse<String> response;
        try
        {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        }
        catch (InterruptedException exception)
        {
            Thread.currentThread().interrupt();
            throw new ServiceException(
                "Open Plantbook " + action + " was interrupted.");
        }
        catch (IOException exception)
        {
            throw new ServiceException(
                "Unable to reach Open Plantbook for " + action + ".");
        }

        if (response.statusCode() != 200)
        {
            throw new ServiceException("Open Plantbook " + action
                + " failed (HTTP " + response.statusCode() + ").",
                response.statusCode());
        }
        return response.body();
    }

    private static JsonObject parseObject(String body, String action)
    {
        try
        {
            JsonElement parsed = JsonParser.parseString(body);
            if (!parsed.isJsonObject())
            {
                throw new ServiceException(
                    "Open Plantbook returned invalid " + action + " data.");
            }
            return parsed.getAsJsonObject();
        }
        catch (JsonParseException exception)
        {
            throw new ServiceException(
                "Open Plantbook returned invalid " + action + " data.");
        }
    }

    private static String findExactPid(JsonArray results, String speciesId)
    {
        String requestedName = normalizeName(speciesId);
        for (JsonElement resultElement : results)
        {
            if (!resultElement.isJsonObject())
            {
                continue;
            }
            JsonObject result = resultElement.getAsJsonObject();
            String pid = readString(result, "pid");
            String displayPid = readString(result, "display_pid");
            if (!pid.isBlank()
                    && (requestedName.equals(normalizeName(pid))
                        || requestedName.equals(normalizeName(displayPid))))
            {
                return pid;
            }
        }
        return null;
    }

    private static String formatCare(JsonObject details)
    {
        JsonObject care = details.has("care") && details.get("care").isJsonObject()
            ? details.getAsJsonObject("care") : null;
        List<String> tips = new ArrayList<>();
        addTip(tips, "Sunlight", readCareField(details, care, "sunlight"));
        addTip(tips, "Watering", readCareField(details, care, "watering"));
        addTip(tips, "Soil", readCareField(details, care, "soil"));
        addTip(tips, "Fertilization", readCareField(details, care, "fertilization"));
        addTip(tips, "Pruning", readCareField(details, care, "pruning"));
        if (tips.isEmpty())
        {
            return null;
        }
        return String.join("; ", tips);
    }

    private static String readCareField(JsonObject details, JsonObject care, String field)
    {
        String value = readString(details, field);
        return value.isBlank() && care != null ? readString(care, field) : value;
    }

    private static void addTip(List<String> tips, String label, String value)
    {
        if (!value.isBlank())
        {
            tips.add(label + ": " + value);
        }
    }

    private String configurationMessage()
    {
        boolean hasClientId = clientId != null && !clientId.isBlank();
        boolean hasClientSecret = clientSecret != null && !clientSecret.isBlank();
        if (hasClientId && hasClientSecret)
        {
            return "";
        }
        return "Open Plantbook care is not configured. Set "
            + CLIENT_ID_ENV + " and " + CLIENT_SECRET_ENV + ".";
    }

    private static CatalogResult withLocalCare(String message, CatalogResult local)
    {
        String care = local.getCareText().isBlank()
            ? message
            : message + " Local catalog tips: " + local.getCareText();
        return new CatalogResult(care, local.getListings());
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

    private static String normalizeName(String value)
    {
        return value.trim().replace('\u00d7', 'x').replaceAll("\\s+", " ")
            .toLowerCase(Locale.ROOT);
    }

    private static String encodeQuery(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String encodePathSegment(String value)
    {
        return encodeQuery(value).replace("+", "%20");
    }
}
