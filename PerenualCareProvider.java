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
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Looks up plant care information from Perenual when configured. */
final class PerenualCareProvider
{
    private static final URI API_BASE = URI.create("https://perenual.com/");
    private static final String API_KEY_ENV = "PERENUAL_API_KEY";

    private final String apiKey;
    private final HttpClient client;
    private final URI apiBase;
    private final ConcurrentMap<String, Optional<String>> careCache =
        new ConcurrentHashMap<>();

    static PerenualCareProvider fromEnvironment()
    {
        return new PerenualCareProvider(System.getenv(API_KEY_ENV),
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
            API_BASE);
    }

    static PerenualCareProvider unconfigured(HttpClient client)
    {
        return new PerenualCareProvider(null, client, API_BASE);
    }

    PerenualCareProvider(String apiKey, HttpClient client, URI apiBase)
    {
        if (client == null || apiBase == null)
        {
            throw new IllegalArgumentException("HTTP client and API base are required");
        }
        this.apiKey = apiKey;
        this.client = client;
        this.apiBase = apiBase;
    }

    boolean isConfigured()
    {
        return apiKey != null && !apiKey.isBlank();
    }

    Optional<String> findCare(String speciesName)
    {
        return findCare(speciesName, "");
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
        JsonArray searchResults = searchSpecies(speciesName);
        long speciesId = findExactSpeciesId(searchResults, speciesName, commonName);
        if (speciesId <= 0 && commonName != null && !commonName.isBlank()
                && !normalizeName(speciesName).equals(normalizeName(commonName)))
        {
            searchResults = searchSpecies(commonName);
            speciesId = findExactSpeciesId(searchResults, speciesName, commonName);
        }

        if (speciesId <= 0)
        {
            return null;
        }

        String detailPath = "/api/v2/species/details/" + speciesId
            + "?key=" + encodeQuery(apiKey);
        return formatCare(getJson(detailPath, "care lookup"));
    }

    private JsonArray searchSpecies(String searchTerm)
    {
        String searchPath = "/api/v2/species-list?key=" + encodeQuery(apiKey)
            + "&q=" + encodeQuery(searchTerm);
        JsonObject search = getJson(searchPath, "species search");
        JsonElement dataElement = search.get("data");
        if (dataElement == null || !dataElement.isJsonArray())
        {
            throw new ServiceException(
                "Perenual returned invalid species search data.");
        }
        return dataElement.getAsJsonArray();
    }

    private JsonObject getJson(String path, String action)
    {
        HttpRequest request = HttpRequest.newBuilder(apiBase.resolve(path))
            .timeout(Duration.ofSeconds(10))
            .header("Accept", "application/json")
            .GET()
            .build();

        HttpResponse<String> response;
        try
        {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        }
        catch (InterruptedException exception)
        {
            Thread.currentThread().interrupt();
            throw new ServiceException("Perenual " + action + " was interrupted.");
        }
        catch (IOException exception)
        {
            throw new ServiceException("Unable to reach Perenual for " + action + ".");
        }

        if (response.statusCode() != 200)
        {
            throw new ServiceException("Perenual " + action
                + " failed (HTTP " + response.statusCode() + ").");
        }
        return parseObject(response.body(), action);
    }

    private static long findExactSpeciesId(JsonArray data, String speciesName,
            String commonName)
    {
        String requestedName = normalizeScientificName(speciesName);
        String requestedCommonName = commonName == null || commonName.isBlank()
            ? "" : normalizeName(commonName);
        for (JsonElement element : data)
        {
            if (!element.isJsonObject())
            {
                continue;
            }
            JsonObject species = element.getAsJsonObject();
            if (!containsExactScientificName(species.get("scientific_name"),
                    requestedName)
                    && !containsExactCommonName(species.get("common_name"),
                        requestedCommonName))
            {
                continue;
            }

            JsonElement id = species.get("id");
            if (id == null || !id.isJsonPrimitive())
            {
                continue;
            }
            try
            {
                long parsedId = id.getAsLong();
                if (parsedId > 0)
                {
                    return parsedId;
                }
            }
            catch (NumberFormatException | UnsupportedOperationException exception)
            {
                continue;
            }
        }
        return -1;
    }

    private static boolean containsExactCommonName(JsonElement names,
            String requestedName)
    {
        return !requestedName.isBlank()
            && names != null
            && names.isJsonPrimitive()
            && requestedName.equals(normalizeName(names.getAsString()));
    }

    private static boolean containsExactScientificName(JsonElement names,
            String requestedName)
    {
        if (names == null || names.isJsonNull())
        {
            return false;
        }
        if (names.isJsonArray())
        {
            for (JsonElement name : names.getAsJsonArray())
            {
                if (name.isJsonPrimitive()
                        && requestedName.equals(
                            normalizeScientificName(name.getAsString())))
                {
                    return true;
                }
            }
            return false;
        }
        return names.isJsonPrimitive()
            && requestedName.equals(normalizeScientificName(names.getAsString()));
    }

    private static String formatCare(JsonObject details)
    {
        List<String> tips = new ArrayList<>();
        String watering = readString(details, "watering");
        JsonElement benchmarkElement = details.get("watering_general_benchmark");
        if (benchmarkElement != null && benchmarkElement.isJsonObject())
        {
            JsonObject benchmark = benchmarkElement.getAsJsonObject();
            String value = readString(benchmark, "value");
            String unit = readString(benchmark, "unit");
            if (!value.isBlank() && !unit.isBlank())
            {
                watering += (watering.isBlank() ? "" : " ")
                    + "(every " + value + " " + unit + ")";
            }
        }
        addTip(tips, "Watering", watering);
        addTip(tips, "Sunlight", readStringOrArray(details, "sunlight"));
        addTip(tips, "Soil", readStringOrArray(details, "soil"));
        addTip(tips, "Pruning", readStringOrArray(details, "pruning_month"));
        addTip(tips, "Maintenance", readString(details, "maintenance"));
        if (tips.isEmpty())
        {
            return null;
        }
        return String.join("; ", tips);
    }

    private static String readStringOrArray(JsonObject object, String field)
    {
        JsonElement element = object.get(field);
        if (element == null || element.isJsonNull())
        {
            return "";
        }
        if (element.isJsonArray())
        {
            List<String> values = new ArrayList<>();
            for (JsonElement value : element.getAsJsonArray())
            {
                if (value.isJsonPrimitive() && !value.getAsString().isBlank())
                {
                    values.add(value.getAsString().trim());
                }
            }
            return String.join(", ", values);
        }
        return element.isJsonPrimitive() ? element.getAsString().trim() : "";
    }

    private static void addTip(List<String> tips, String label, String value)
    {
        if (value != null && !value.isBlank())
        {
            tips.add(label + ": " + value);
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

    private static JsonObject parseObject(String body, String action)
    {
        try
        {
            JsonElement parsed = JsonParser.parseString(body);
            if (!parsed.isJsonObject())
            {
                throw new ServiceException(
                    "Perenual returned invalid " + action + " data.");
            }
            return parsed.getAsJsonObject();
        }
        catch (JsonParseException exception)
        {
            throw new ServiceException(
                "Perenual returned invalid " + action + " data.");
        }
    }

    private static String normalizeName(String value)
    {
        return value.trim().replace('\u00d7', 'x').replaceAll("\\s+", " ")
            .toLowerCase(Locale.ROOT);
    }

    private static String normalizeScientificName(String value)
    {
        String[] parts = normalizeName(value).split(" ");
        if (parts.length < 2)
        {
            return String.join(" ", parts);
        }
        int nameLength = "x".equals(parts[1]) ? 3 : 2;
        if (parts.length < nameLength)
        {
            return String.join(" ", parts);
        }
        return String.join(" ", Arrays.copyOf(parts, nameLength));
    }

    private static String encodeQuery(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
