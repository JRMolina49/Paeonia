import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class OpenPlantbookCatalogTest
{
    @Test
    public void retrievesExactSpeciesCareAndCachesIt() throws Exception
    {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger searchRequests = new AtomicInteger();
        AtomicInteger detailRequests = new AtomicInteger();
        AtomicReference<String> tokenForm = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> detailPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                tokenRequests.incrementAndGet();
                tokenForm.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
                respond(exchange, 200,
                    "{\"access_token\":\"test-token\",\"expires_in\":86400}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                searchRequests.incrementAndGet();
                authorization.set(exchange.getRequestHeaders()
                    .getFirst("Authorization"));
                respond(exchange, 200,
                    "{\"count\":3,\"results\":["
                        + "{\"display_pid\":\"Aloe vera\"},"
                        + "{\"pid\":\"aloe vera var. wrong\","
                        + "\"display_pid\":\"Aloe vera var. wrong\"},"
                        + "{\"pid\":\"aloe vera\",\"display_pid\":\"Aloe vera\"}]}");
            }
            else if (path.startsWith("/api/v1/plant/detail/"))
            {
                detailRequests.incrementAndGet();
                detailPath.set(exchange.getRequestURI().toASCIIString());
                respond(exchange, 200,
                    "{\"pid\":\"aloe vera\",\"sunlight\":\"Bright, indirect light\","
                        + "\"watering\":\"Let the top soil dry\","
                        + "\"soil\":\"Well-drained\"}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = URI.create(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/");
            OpenPlantbookCatalog catalog = new OpenPlantbookCatalog(
                localCatalog(), "client id", "client secret",
                HttpClient.newHttpClient(), apiBase);

            CatalogResult first = catalog.lookup("Aloe vera");
            CatalogResult second = catalog.lookup("Aloe vera");

            assertTrue(first.getCareText().contains("Sunlight: Bright, indirect light"));
            assertTrue(first.getCareText().contains("Watering: Let the top soil dry"));
            assertTrue(first.getCareText().contains("Soil: Well-drained"));
            assertEquals(first.getCareText(), second.getCareText());
            assertEquals(1, tokenRequests.get());
            assertEquals(1, searchRequests.get());
            assertEquals(1, detailRequests.get());
            assertEquals("grant_type=client_credentials&client_id=client+id&client_secret=client+secret",
                tokenForm.get());
            assertEquals("Bearer test-token", authorization.get());
            assertTrue(detailPath.get().contains("/api/v1/plant/detail/aloe%20vera/"));
            assertTrue(detailPath.get().contains("include=care"));
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void displaysCareForEveryPlantReturnedByIdentification() throws Exception
    {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"test-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                String query = exchange.getRequestURI().getRawQuery();
                if (query.contains("alias=Aloe+vera"))
                {
                    respond(exchange, 200,
                        "{\"results\":[{\"pid\":\"aloe vera\","
                            + "\"display_pid\":\"Aloe vera\"}]}");
                }
                else
                {
                    respond(exchange, 200,
                        "{\"results\":[{\"pid\":\"monstera deliciosa\","
                            + "\"display_pid\":\"Monstera deliciosa\"}]}");
                }
            }
            else if (path.startsWith("/api/v1/plant/detail/"))
            {
                String rawPath = exchange.getRequestURI().getRawPath();
                String care = rawPath.contains("aloe%20vera")
                    ? "{\"watering\":\"Let the soil dry between waterings\"}"
                    : "{\"watering\":\"Water when the top soil dries\"}";
                respond(exchange, 200, care);
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = URI.create(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/");
            OpenPlantbookCatalog catalog = new OpenPlantbookCatalog(
                new LocalPlantCatalog(List.of(), List.of()), "client", "secret",
                HttpClient.newHttpClient(), apiBase);
            PlantModel model = new PlantModel(image -> List.of(
                new Identification("Aloe vera", "Aloe vera", "Aloe", 0.9),
                new Identification("Monstera deliciosa", "Monstera deliciosa",
                    "Monstera", 0.8)), catalog);

            model.identify(TestSupport.image());

            List<PlantDetails> plants = model.snapshot().getPlant();
            assertEquals(2, plants.size());
            assertTrue(plants.get(0).getCareText()
                .contains("Let the soil dry between waterings"));
            assertTrue(plants.get(1).getCareText()
                .contains("Water when the top soil dries"));
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void reportsMissingCredentialsAndKeepsLocalTips()
    {
        OpenPlantbookCatalog catalog = new OpenPlantbookCatalog(
            localCatalog(), null, null, HttpClient.newHttpClient(),
            URI.create("http://127.0.0.1:1/"));

        CatalogResult result = catalog.lookup("Aloe vera");

        assertTrue(result.getCareText().contains("OPENPLANTBOOK_CLIENT_ID"));
        assertTrue(result.getCareText().contains("Local catalog tips: Local care."));
    }

    @Test
    public void reportsNoExactSpeciesMatchAndKeepsLocalTips() throws Exception
    {
        AtomicInteger detailRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"test-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                respond(exchange, 200,
                    "{\"count\":1,\"results\":["
                        + "{\"pid\":\"aloe vera var. wrong\","
                        + "\"display_pid\":\"Aloe vera var. wrong\"}]}");
            }
            else if (path.startsWith("/api/v1/plant/detail/"))
            {
                detailRequests.incrementAndGet();
                respond(exchange, 200, "{}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = URI.create(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/");
            OpenPlantbookCatalog catalog = new OpenPlantbookCatalog(
                localCatalog(), "client", "secret",
                HttpClient.newHttpClient(), apiBase);

            CatalogResult result = catalog.lookup("Aloe vera");

            assertTrue(result.getCareText().contains("No care information"));
            assertTrue(result.getCareText().contains("Local catalog tips: Local care."));
            assertEquals(0, detailRequests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void usesCrawl4AiForRateLimitButNotOtherOpenPlantbookErrors()
            throws Exception
    {
        AtomicInteger crawlRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"test-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                int status = exchange.getRequestURI().getRawQuery()
                        .contains("alias=Aloe+vera") ? 429 : 500;
                respond(exchange, status, "{}");
            }
            else if ("/tools/answer".equals(path))
            {
                crawlRequests.incrementAndGet();
                respond(exchange, 200,
                    "{\"data\":{\"answered\":true,\"answer\":{"
                        + "\"text\":\"{\\\"watering\\\":\\\"Water when the surface dries\\\","
                        + "\\\"sunlight\\\":\\\"Bright light\\\",\\\"soil\\\":\\\"\\\","
                        + "\\\"pruning\\\":\\\"\\\",\\\"maintenance\\\":\\\"\\\"}\","
                        + "\"sources\":[{\"title\":\"Extension\","
                        + "\"url\":\"https://plants.example.edu/aloe\"}]}}}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = URI.create(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/");
            HttpClient client = HttpClient.newHttpClient();
            OpenPlantbookCatalog catalog = new OpenPlantbookCatalog(
                localCatalog(), "client", "secret", client, apiBase,
                new Crawl4AiCareProvider("crawl-test-key", client,
                    apiBase.resolve("/tools/answer")));

            CatalogResult rateLimited = catalog.lookup("Aloe vera");
            CatalogResult unavailable = catalog.lookup("Monstera deliciosa");

            assertTrue(rateLimited.getCareText()
                .contains("Watering: Water when the surface dries"));
            assertTrue(rateLimited.getCareText()
                .contains("https://plants.example.edu/aloe"));
            assertTrue(unavailable.getCareText().contains("HTTP 500"));
            assertEquals(1, crawlRequests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    private static PlantCatalog localCatalog()
    {
        return new LocalPlantCatalog(
            List.of(new PlantDetails("Aloe vera", "Aloe vera", "Aloe",
                "Local care.", 0.0)),
            List.of());
    }

    private static void respond(HttpExchange exchange, int status, String body)
            throws IOException
    {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, response.length);
        try (java.io.OutputStream output = exchange.getResponseBody())
        {
            output.write(response);
        }
    }
}
