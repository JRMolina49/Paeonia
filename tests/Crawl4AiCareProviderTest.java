import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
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

public class Crawl4AiCareProviderTest
{
    @Test
    public void usesSourcedWebCareAfterOpenPlantbookHasNoData()
            throws Exception
    {
        AtomicInteger answerRequests = new AtomicInteger();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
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
            else if ("/tools/answer".equals(path))
            {
                answerRequests.incrementAndGet();
                authorization.set(exchange.getRequestHeaders()
                    .getFirst("Authorization"));
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
                respond(exchange, 200, answerResponse(true, true));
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
                new Crawl4AiCareProvider("crawl-test-key", client,
                    apiBase.resolve("/tools/answer")));

            CatalogResult first = catalog.lookup("Aloe vera", "Aloe");
            CatalogResult second = catalog.lookup("Aloe vera", "Aloe");

            assertTrue(first.getCareText()
                .contains("Watering: Let the soil dry between waterings"));
            assertTrue(first.getCareText()
                .contains("Sunlight: Bright, indirect light"));
            assertTrue(first.getCareText()
                .contains("University Extension (https://plants.example.edu/aloe)"));
            assertFalse(first.getCareText().contains("Crawl4AI"));
            assertEquals(first.getCareText(), second.getCareText());
            assertEquals("Bearer crawl-test-key", authorization.get());
            assertTrue(requestBody.get().contains("Aloe (scientific name: Aloe vera)"));
            assertTrue(requestBody.get().contains("\"schema\""));
            assertEquals(1, answerRequests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    @Test
    public void requiresSourcedCareAndReportsCloudErrors() throws Exception
    {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = startServer(exchange ->
        {
            if (requests.incrementAndGet() == 1)
            {
                respond(exchange, 200, answerResponse(true, false));
            }
            else
            {
                respond(exchange, 429, "{}");
            }
        });
        server.start();
        try
        {
            Crawl4AiCareProvider provider = new Crawl4AiCareProvider(
                "crawl-test-key", HttpClient.newHttpClient(), apiBase(server));

            assertTrue(provider.findCare("Aloe vera", "").isEmpty());
            try
            {
                provider.findCare("Monstera deliciosa", "");
                fail("Expected the HTTP error to be reported");
            }
            catch (ServiceException exception)
            {
                assertTrue(exception.getMessage().contains("HTTP 429"));
            }
            assertEquals(2, requests.get());
        }
        finally
        {
            server.stop(0);
        }
    }

    private static String answerResponse(boolean answered, boolean includeSource)
    {
        JsonObject care = new JsonObject();
        care.addProperty("watering", "Let the soil dry between waterings");
        care.addProperty("sunlight", "Bright, indirect light");
        care.addProperty("soil", "");
        care.addProperty("pruning", "");
        care.addProperty("maintenance", "");

        JsonArray sources = new JsonArray();
        if (includeSource)
        {
            JsonObject source = new JsonObject();
            source.addProperty("title", "University Extension");
            source.addProperty("url", "https://plants.example.edu/aloe");
            sources.add(source);
        }

        JsonObject answer = new JsonObject();
        answer.addProperty("text", care.toString());
        answer.add("sources", sources);
        JsonObject data = new JsonObject();
        data.addProperty("answered", answered);
        data.add("answer", answer);
        JsonObject response = new JsonObject();
        response.add("data", data);
        return response.toString();
    }

    private static HttpServer startServer(
            com.sun.net.httpserver.HttpHandler handler) throws IOException
    {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        return server;
    }

    private static URI apiBase(HttpServer server)
    {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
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
