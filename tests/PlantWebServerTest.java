import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class PlantWebServerTest
{
    @Test
    public void browserWorkflowUsesModelAndServesInterface() throws Exception
    {
        Listing listing = new Listing("listing-1", "species-1", "Sample plant",
            "Demo plant", 500);
        PlantModel model = new PlantModel(
            image -> List.of(new Identification(
                "species-1", "Scientific plant", "Common plant", 0.9)),
            speciesId -> new CatalogResult("Water weekly", List.of(listing)));

        try (PlantWebServer server = new PlantWebServer(
                new InetSocketAddress("127.0.0.1", 0), model, false, null))
        {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            HttpResponse<String> page = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("Paeonia"));

            HttpResponse<String> identified = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/identify"))
                    .header("Content-Type", "image/png")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(TestSupport.image()))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, identified.statusCode());
            JsonObject snapshot = JsonParser.parseString(identified.body()).getAsJsonObject();
            assertEquals("Common plant",
                snapshot.getAsJsonArray("plant").get(0).getAsJsonObject()
                    .get("commonName").getAsString());
            assertEquals(1, snapshot.getAsJsonArray("listings").size());

            HttpResponse<String> added = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/cart/add"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"listingId\":\"listing-1\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, added.statusCode());
            assertEquals(1, JsonParser.parseString(added.body()).getAsJsonObject()
                .getAsJsonArray("cart").size());

            HttpResponse<String> checkout = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/cart/checkout"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, checkout.statusCode());
            assertEquals(0, JsonParser.parseString(checkout.body()).getAsJsonObject()
                .getAsJsonObject("snapshot").getAsJsonArray("cart").size());
        }
    }

    @Test
    public void browserCanAddGenericSampleListingForUncataloguedSpecies()
            throws Exception
    {
        PlantModel model = new PlantModel(
            image -> List.of(new Identification(
                "orchid-species", "Orchidaceae example", "Example orchid", 0.9)),
            speciesId -> new CatalogResult("", List.of()));

        try (PlantWebServer server = new PlantWebServer(
                new InetSocketAddress("127.0.0.1", 0), model, false, null))
        {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            HttpResponse<String> identified = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/identify"))
                    .header("Content-Type", "image/png")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(TestSupport.image()))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, identified.statusCode());

            JsonObject snapshot = JsonParser.parseString(identified.body())
                .getAsJsonObject();
            JsonObject listing = snapshot.getAsJsonArray("listings")
                .get(0).getAsJsonObject();
            assertEquals("orchid-species", listing.get("speciesId").getAsString());
            assertEquals("Orchidaceae example (not for sale)",
                listing.get("displayName").getAsString());

            HttpResponse<String> added = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/cart/add"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"listingId\":\""
                            + listing.get("id").getAsString() + "\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, added.statusCode());
            assertEquals(1, JsonParser.parseString(added.body()).getAsJsonObject()
                .getAsJsonArray("cart").size());
        }
    }

    @Test
    public void networkModeRequiresAccessToken() throws Exception
    {
        PlantModel model = new PlantModel(
            image -> List.of(),
            speciesId -> new CatalogResult("", List.of()));

        try (PlantWebServer server = new PlantWebServer(
                new InetSocketAddress("127.0.0.1", 0), model, false, "local-secret"))
        {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            URI statusUri = URI.create(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/status");

            HttpResponse<String> denied = client.send(
                HttpRequest.newBuilder(statusUri).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(401, denied.statusCode());

            HttpResponse<String> allowed = client.send(
                HttpRequest.newBuilder(statusUri)
                    .header("Authorization", "Bearer local-secret")
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, allowed.statusCode());
        }
    }

    @Test
    public void serviceFailureShowsGenericErrorToBrowser() throws Exception
    {
        PlantModel model = new PlantModel(
            image -> {
                throw new ServiceException("PlantNet service returned status: 401");
            },
            speciesId -> new CatalogResult("", List.of()));

        try (PlantWebServer server = new PlantWebServer(
                new InetSocketAddress("127.0.0.1", 0), model, false, null))
        {
            server.start();
            String url = "http://127.0.0.1:" + server.getAddress().getPort()
                + "/api/identify";
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "image/png")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(TestSupport.image()))
                    .build(),
                HttpResponse.BodyHandlers.ofString());

            assertEquals(502, response.statusCode());
            assertTrue(response.body().contains("identification service is unavailable"));
            assertFalse(response.body().contains("401"));
        }
    }
}
