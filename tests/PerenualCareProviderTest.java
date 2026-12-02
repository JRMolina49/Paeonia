import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

public class PerenualCareProviderTest
{
    @Test
    public void usesPerenualForExactSpeciesWhenOpenPlantbookHasNoCare()
            throws Exception
    {
        AtomicInteger perenualSearches = new AtomicInteger();
        AtomicInteger perenualDetails = new AtomicInteger();
        AtomicReference<String> searchQuery = new AtomicReference<>();
        HttpServer server = startServer(exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"opb-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                respond(exchange, 200, "{\"results\":[]}");
            }
            else if ("/api/v2/species-list".equals(path))
            {
                perenualSearches.incrementAndGet();
                searchQuery.set(exchange.getRequestURI().getRawQuery());
                respond(exchange, 200,
                    "{\"data\":[{\"id\":42,"
                        + "\"scientific_name\":[\"Aloe vera (L.) Burm.f.\"]}]}");
            }
            else if ("/api/v2/species/details/42".equals(path))
            {
                perenualDetails.incrementAndGet();
                respond(exchange, 200,
                    "{\"watering\":\"Average\","
                        + "\"watering_general_benchmark\":{\"value\":\"5-7\","
                        + "\"unit\":\"days\"},"
                        + "\"sunlight\":[\"Part shade\",\"Full sun\"],"
                        + "\"soil\":[\"Well-drained\"],"
                        + "\"pruning_month\":[\"March\",\"April\"]}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = apiBase(server);
            PerenualCareProvider perenual = new PerenualCareProvider(
                "perenual-test-key", HttpClient.newHttpClient(), apiBase);
            OpenPlantbookCatalog catalog = catalog(apiBase, perenual);

            CatalogResult first = catalog.lookup("Aloe vera");
            CatalogResult second = catalog.lookup("Aloe vera");

            assertTrue(first.getCareText().contains("Watering: Average (every 5-7 days)"));
            assertTrue(first.getCareText().contains("Sunlight: Part shade, Full sun"));
            assertTrue(first.getCareText().contains("Soil: Well-drained"));
            assertTrue(first.getCareText().contains("Pruning: March, April"));
            assertFalse(first.getCareText().contains("Perenual"));
            assertEquals(first.getCareText(), second.getCareText());
            assertTrue(searchQuery.get().contains("key=perenual-test-key"));
            assertEquals(1, perenualSearches.get());
            assertEquals(1, perenualDetails.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void prefersOpenPlantbookWhenItHasCare() throws Exception
    {
        AtomicInteger perenualRequests = new AtomicInteger();
        HttpServer server = startServer(exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"opb-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                respond(exchange, 200,
                    "{\"results\":[{\"pid\":\"aloe vera\","
                        + "\"display_pid\":\"Aloe vera\"}]}");
            }
            else if (path.startsWith("/api/v1/plant/detail/"))
            {
                respond(exchange, 200, "{\"watering\":\"Water sparingly\"}");
            }
            else
            {
                perenualRequests.incrementAndGet();
                respond(exchange, 500, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = apiBase(server);
            OpenPlantbookCatalog catalog = catalog(apiBase,
                new PerenualCareProvider("perenual-test-key",
                    HttpClient.newHttpClient(), apiBase));

            CatalogResult result = catalog.lookup("Aloe vera");

            assertTrue(result.getCareText().contains("Watering: Water sparingly"));
            assertFalse(result.getCareText().contains("Open Plantbook"));
            assertEquals(0, perenualRequests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void findsPerenualPlantByCommonNameWhenScientificNameIsASynonym()
            throws Exception
    {
        AtomicInteger searchRequests = new AtomicInteger();
        HttpServer server = startServer(exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"opb-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                respond(exchange, 200, "{\"results\":[]}");
            }
            else if ("/api/v2/species-list".equals(path))
            {
                searchRequests.incrementAndGet();
                if (exchange.getRequestURI().getRawQuery()
                        .contains("q=Dracaena+trifasciata"))
                {
                    respond(exchange, 200, "{\"data\":[]}");
                }
                else
                {
                    respond(exchange, 200,
                        "{\"data\":[{\"id\":721,\"common_name\":\"Snake Plant\","
                            + "\"scientific_name\":[\"Sansevieria trifasciata\"]}]}");
                }
            }
            else if ("/api/v2/species/details/721".equals(path))
            {
                respond(exchange, 200,
                    "{\"watering\":\"Minimum\",\"sunlight\":[\"Low\"]}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = apiBase(server);
            OpenPlantbookCatalog catalog = catalog(apiBase,
                new PerenualCareProvider("perenual-test-key",
                    HttpClient.newHttpClient(), apiBase));
            PlantModel model = new PlantModel(image -> List.of(
                new Identification("Dracaena trifasciata",
                    "Dracaena trifasciata (Prain) Mabb.", "Snake plant", 0.9)),
                catalog);

            model.identify(TestSupport.image());

            String care = model.snapshot().getPlant().get(0).getCareText();
            assertTrue(care.contains("Watering: Minimum"));
            assertTrue(care.contains("Sunlight: Low"));
            assertEquals(2, searchRequests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void doesNotUsePerenualWhenOpenPlantbookRequestFails() throws Exception
    {
        AtomicInteger perenualRequests = new AtomicInteger();
        HttpServer server = startServer(exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 503, "{}");
            }
            else if ("/api/v2/species-list".equals(path))
            {
                perenualRequests.incrementAndGet();
                respond(exchange, 200,
                    "{\"data\":[{\"id\":42,\"scientific_name\":[\"Aloe vera\"]}]}");
            }
            else if ("/api/v2/species/details/42".equals(path))
            {
                respond(exchange, 200,
                    "{\"watering\":\"Water when the soil is dry\"}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = apiBase(server);
            OpenPlantbookCatalog catalog = catalog(apiBase,
                new PerenualCareProvider("perenual-test-key",
                    HttpClient.newHttpClient(), apiBase));

            CatalogResult result = catalog.lookup("Aloe vera");

            assertTrue(result.getCareText()
                .contains("Open Plantbook authentication failed (HTTP 503)"));
            assertFalse(result.getCareText().contains("Perenual"));
            assertEquals(0, perenualRequests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void rejectsNonExactPerenualSpeciesMatchesAndKeepsLocalTips()
            throws Exception
    {
        AtomicInteger detailRequests = new AtomicInteger();
        HttpServer server = startServer(exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"opb-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                respond(exchange, 200, "{\"results\":[]}");
            }
            else if ("/api/v2/species-list".equals(path))
            {
                respond(exchange, 200,
                    "{\"data\":[{\"id\":42,"
                        + "\"scientific_name\":[\"Aloe ferox\"]}]}");
            }
            else if (path.startsWith("/api/v2/species/details/"))
            {
                detailRequests.incrementAndGet();
                respond(exchange, 200, "{\"watering\":\"Wrong plant\"}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = apiBase(server);
            OpenPlantbookCatalog catalog = catalog(apiBase,
                new PerenualCareProvider("perenual-test-key",
                    HttpClient.newHttpClient(), apiBase));

            CatalogResult result = catalog.lookup("Aloe vera");

            assertTrue(result.getCareText().contains("Perenual has no exact match"));
            assertTrue(result.getCareText().contains("Local catalog tips: Local care."));
            assertEquals(0, detailRequests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void reportsPerenualRateLimitAndKeepsLocalTips() throws Exception
    {
        HttpServer server = startServer(exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"opb-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                respond(exchange, 200, "{\"results\":[]}");
            }
            else if ("/api/v2/species-list".equals(path))
            {
                respond(exchange, 429, "{}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = apiBase(server);
            OpenPlantbookCatalog catalog = catalog(apiBase,
                new PerenualCareProvider("perenual-test-key",
                    HttpClient.newHttpClient(), apiBase));

            CatalogResult result = catalog.lookup("Aloe vera");

            assertTrue(result.getCareText().contains("Perenual species search failed (HTTP 429)"));
            assertTrue(result.getCareText().contains("Local catalog tips: Local care."));
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void explainsWhenPerenualFallbackIsNotConfigured() throws Exception
    {
        HttpServer server = startServer(exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            if ("/api/v1/token/".equals(path))
            {
                respond(exchange, 200,
                    "{\"access_token\":\"opb-token\",\"expires_in\":3600}");
            }
            else if ("/api/v1/plant/search".equals(path))
            {
                respond(exchange, 200, "{\"results\":[]}");
            }
            else
            {
                respond(exchange, 404, "{}");
            }
        });
        server.start();
        try
        {
            URI apiBase = apiBase(server);
            HttpClient client = HttpClient.newHttpClient();
            OpenPlantbookCatalog catalog = new OpenPlantbookCatalog(
                localCatalog(), "opb-id", "opb-secret", client, apiBase,
                PerenualCareProvider.unconfigured(client));

            CatalogResult result = catalog.lookup("Aloe vera");

            assertTrue(result.getCareText().contains("PERENUAL_API_KEY"));
            assertTrue(result.getCareText().contains("Local catalog tips: Local care."));
        }
        finally
        {
            server.stop(0);
        }
    }

    private static OpenPlantbookCatalog catalog(URI apiBase,
            PerenualCareProvider perenual)
    {
        HttpClient client = HttpClient.newHttpClient();
        return new OpenPlantbookCatalog(localCatalog(), "opb-id", "opb-secret",
            client, apiBase, perenual);
    }

    private static URI apiBase(HttpServer server)
    {
        return URI.create("http://127.0.0.1:"
            + server.getAddress().getPort() + "/");
    }

    private static PlantCatalog localCatalog()
    {
        return new LocalPlantCatalog(
            List.of(new PlantDetails("Aloe vera", "Aloe vera", "Aloe",
                "Local care.", 0.0)),
            List.of());
    }

    private static HttpServer startServer(
            com.sun.net.httpserver.HttpHandler handler) throws IOException
    {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        return server;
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
