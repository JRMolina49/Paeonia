import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Serves the browser interface and forwards its actions to the existing model.
 * By default, the server is available only on this computer.
 */
public final class PlantWebServer implements AutoCloseable
{
    private static final int DEFAULT_PORT = 8080;
    private static final int MAX_REQUEST_BYTES = 8 * 1024 * 1024;
    private static final Gson GSON = new Gson();

    private final HttpServer server;
    private final PlantModel model;
    private final boolean demo;
    private final String accessToken;
    private final ExecutorService executor;

    PlantWebServer(InetSocketAddress address, PlantModel model,
            boolean demo, String accessToken) throws IOException
    {
        if (address == null || model == null)
        {
            throw new IllegalArgumentException("Address and model are required");
        }
        this.model = model;
        this.demo = demo;
        this.accessToken = accessToken;
        server = HttpServer.create(address, 0);
        executor = Executors.newFixedThreadPool(4);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    public static void main(String[] args) throws IOException
    {
        boolean allowLan = false;
        boolean lanDemo = false;
        boolean lanLiveDemo = false;
        int port = DEFAULT_PORT;
        for (String arg : args)
        {
            if ("--lan".equals(arg))
            {
                allowLan = true;
            }
            else if ("--lan-demo".equals(arg))
            {
                allowLan = true;
                lanDemo = true;
            }
            else if ("--lan-live-demo".equals(arg))
            {
                allowLan = true;
                lanLiveDemo = true;
            }
            else if (arg.startsWith("--port="))
            {
                try
                {
                    port = Integer.parseInt(arg.substring("--port=".length()));
                }
                catch (NumberFormatException exception)
                {
                    throw new IllegalArgumentException("Port must be a number", exception);
                }
            }
            else
            {
                throw new IllegalArgumentException("Unknown option: " + arg);
            }
        }
        if (lanDemo && lanLiveDemo)
        {
            throw new IllegalArgumentException(
                "--lan-demo and --lan-live-demo cannot be used together");
        }
        if (port < 1 || port > 65535)
        {
            throw new IllegalArgumentException("Port must be between 1 and 65535");
        }

        String accessToken = null;
        InetSocketAddress address = new InetSocketAddress(
            InetAddress.getLoopbackAddress(), port);
        if (allowLan)
        {
            if (!lanDemo && !lanLiveDemo)
            {
                accessToken = System.getenv("PAEONIA_WEB_TOKEN");
                if (accessToken == null || accessToken.isBlank())
                {
                    throw new IllegalStateException(
                        "Set PAEONIA_WEB_TOKEN before using --lan");
                }
            }
            address = new InetSocketAddress(port);
        }

        String apiKey = System.getenv("PLANTNET_API_KEY");
        if (lanLiveDemo && (apiKey == null || apiKey.isBlank()))
        {
            throw new IllegalStateException(
                "Set PLANTNET_API_KEY before using --lan-live-demo");
        }
        boolean demo = lanDemo || apiKey == null || apiKey.isBlank();
        PlantIdentifier identifier = demo
            ? image -> List.of(new Identification("Aloe vera",
                "Aloe vera", "Aloe", 1.0))
            : new PlantNetIdentifier(apiKey);
        PlantCatalog localCatalog = DemoPlantCatalog.create();
        PlantCatalog catalog = demo
            ? localCatalog
            : OpenPlantbookCatalog.fromEnvironment(localCatalog);
        PlantModel model = new PlantModel(identifier, catalog);
        if (demo)
        {
            ByteArrayOutputStream sampleImage = new ByteArrayOutputStream();
            ImageIO.write(new java.awt.image.BufferedImage(
                1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", sampleImage);
            model.identify(sampleImage.toByteArray());
        }

        PlantWebServer app = new PlantWebServer(address, model, demo, accessToken);
        Runtime.getRuntime().addShutdownHook(
            new Thread(app::close, "paeonia-web-server-shutdown"));
        app.start();
        String mode = demo ? "offline demo" : "live PlantNet";
        System.out.println("Paeonia browser app (" + mode + ") is running.");
        if (allowLan)
        {
            System.out.println("Laptop: http://localhost:" + port);
            printLanAddresses(port);
            if (lanDemo)
            {
                System.out.println(
                    "WARNING: Token-free demo mode; any device on this local network can access it.");
            }
            else if (lanLiveDemo)
            {
                System.out.println(
                    "WARNING: Token-free live mode; any device on this local network can make PlantNet requests.");
                System.out.println(
                    "Requests may consume the configured PlantNet API quota.");
            }
            else
            {
                System.out.println(
                    "The browser will ask for the PAEONIA_WEB_TOKEN value.");
            }
            System.out.println(
                "Use this only on a trusted private network; this local server uses HTTP.");
        }
        else
        {
            System.out.println("Open http://localhost:" + port + " in your browser.");
        }
        System.out.println("Press Ctrl+C to stop the server.");
    }

    void start()
    {
        server.start();
    }

    InetSocketAddress getAddress()
    {
        return server.getAddress();
    }

    @Override
    public void close()
    {
        server.stop(0);
        executor.shutdown();
        try
        {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS))
            {
                executor.shutdownNow();
            }
        }
        catch (InterruptedException exception)
        {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void handle(HttpExchange exchange) throws IOException
    {
        addSecurityHeaders(exchange.getResponseHeaders());
        try
        {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/api/") && !hasAccess(exchange))
            {
                sendError(exchange, 401, "Access token required");
            }
            else if ("/api/status".equals(path))
            {
                handleStatus(exchange);
            }
            else if ("/api/snapshot".equals(path))
            {
                handleSnapshot(exchange);
            }
            else if ("/api/identify".equals(path))
            {
                handleIdentify(exchange);
            }
            else if ("/api/cart/add".equals(path))
            {
                handleAddToCart(exchange);
            }
            else if ("/api/cart/checkout".equals(path))
            {
                handleCheckout(exchange);
            }
            else
            {
                serveStatic(exchange, path);
            }
        }
        catch (RequestTooLargeException exception)
        {
            sendError(exchange, 413, "Request is too large");
        }
        catch (IOException exception)
        {
            System.err.println("Browser request failed: " + exception.getMessage());
        }
        finally
        {
            exchange.close();
        }
    }

    private void handleStatus(HttpExchange exchange) throws IOException
    {
        if (!requireMethod(exchange, "GET"))
        {
            return;
        }
        JsonObject status = new JsonObject();
        status.addProperty("demo", demo);
        status.addProperty("message", demo
            ? "Offline demo: any supported image returns sample aloe results."
            : "Live PlantNet identification. Listings and checkout are demonstrations.");
        sendJson(exchange, 200, status);
    }

    private void handleSnapshot(HttpExchange exchange) throws IOException
    {
        if (!requireMethod(exchange, "GET"))
        {
            return;
        }
        synchronized (model)
        {
            sendJson(exchange, 200, GSON.toJsonTree(model.snapshot()));
        }
    }

    private void handleIdentify(HttpExchange exchange) throws IOException
    {
        if (!requireMethod(exchange, "POST"))
        {
            return;
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null
                || !contentType.toLowerCase(Locale.ROOT).startsWith("image/"))
        {
            sendError(exchange, 415, "Send a supported image");
            return;
        }

        byte[] image = readLimited(exchange.getRequestBody());
        synchronized (model)
        {
            try
            {
                model.identify(image);
                sendJson(exchange, 200, GSON.toJsonTree(model.snapshot()));
            }
            catch (IllegalArgumentException exception)
            {
                sendError(exchange, 400, exception.getMessage());
            }
            catch (ServiceException exception)
            {
                System.err.println("PlantNet request failed: " + exception.getMessage());
                sendError(exchange, 502,
                    "The identification service is unavailable. Please try again later.");
            }
            catch (IllegalStateException exception)
            {
                System.err.println("PlantNet response was rejected: " + exception.getMessage());
                sendError(exchange, 502,
                    "The identification service returned invalid data.");
            }
        }
    }

    private void handleAddToCart(HttpExchange exchange) throws IOException
    {
        if (!requireMethod(exchange, "POST"))
        {
            return;
        }
        JsonObject request;
        try
        {
            JsonElement parsed = JsonParser.parseString(
                new String(readLimited(exchange.getRequestBody()), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject())
            {
                sendError(exchange, 400, "Invalid listing request");
                return;
            }
            request = parsed.getAsJsonObject();
        }
        catch (JsonParseException exception)
        {
            sendError(exchange, 400, "Invalid listing request");
            return;
        }

        JsonElement id = request.get("listingId");
        if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString())
        {
            sendError(exchange, 400, "Select an available listing");
            return;
        }
        synchronized (model)
        {
            try
            {
                model.addToCart(id.getAsString());
                sendJson(exchange, 200, GSON.toJsonTree(model.snapshot()));
            }
            catch (IllegalArgumentException exception)
            {
                sendError(exchange, 400, "Select an available listing");
            }
        }
    }

    private void handleCheckout(HttpExchange exchange) throws IOException
    {
        if (!requireMethod(exchange, "POST"))
        {
            return;
        }
        synchronized (model)
        {
            try
            {
                CartItem item = model.checkoutNext();
                JsonObject result = new JsonObject();
                result.add("checkedOut", GSON.toJsonTree(item));
                result.add("snapshot", GSON.toJsonTree(model.snapshot()));
                sendJson(exchange, 200, result);
            }
            catch (java.util.NoSuchElementException exception)
            {
                sendError(exchange, 409, "Your cart is empty");
            }
        }
    }

    private boolean hasAccess(HttpExchange exchange)
    {
        if (accessToken == null)
        {
            return true;
        }
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        String expected = "Bearer " + accessToken;
        return authorization != null && MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            authorization.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean requireMethod(HttpExchange exchange, String method)
            throws IOException
    {
        if (method.equals(exchange.getRequestMethod()))
        {
            return true;
        }
        exchange.getResponseHeaders().set("Allow", method);
        sendError(exchange, 405, "Method not allowed");
        return false;
    }

    private static void serveStatic(HttpExchange exchange, String path) throws IOException
    {
        if (!"GET".equals(exchange.getRequestMethod()))
        {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendError(exchange, 405, "Method not allowed");
            return;
        }

        String resource;
        String contentType;
        if ("/".equals(path) || "/index.html".equals(path))
        {
            resource = "web/index.html";
            contentType = "text/html; charset=utf-8";
        }
        else if ("/styles.css".equals(path))
        {
            resource = "web/styles.css";
            contentType = "text/css; charset=utf-8";
        }
        else if ("/app.js".equals(path))
        {
            resource = "web/app.js";
            contentType = "text/javascript; charset=utf-8";
        }
        else
        {
            sendError(exchange, 404, "Not found");
            return;
        }

        try (InputStream input = PlantWebServer.class.getClassLoader()
                .getResourceAsStream(resource))
        {
            if (input == null)
            {
                sendError(exchange, 404, "Browser interface is unavailable");
                return;
            }
            byte[] body = input.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static byte[] readLimited(InputStream input) throws IOException
    {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1)
        {
            total += read;
            if (total > MAX_REQUEST_BYTES)
            {
                throw new RequestTooLargeException();
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static void sendJson(HttpExchange exchange, int status, JsonElement value)
            throws IOException
    {
        byte[] body = GSON.toJson(value).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static void sendError(HttpExchange exchange, int status, String message)
            throws IOException
    {
        JsonObject error = new JsonObject();
        error.addProperty("error", message == null || message.isBlank()
            ? "Request could not be completed" : message);
        sendJson(exchange, status, error);
    }

    private static void addSecurityHeaders(Headers headers)
    {
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy",
            "default-src 'self'; img-src 'self' data: blob: https://plantnet.org "
                + "https://*.plantnet.org; media-src 'self' blob:; "
                + "style-src 'self'; script-src 'self'; connect-src 'self'; "
                + "base-uri 'none'; form-action 'self'; frame-ancestors 'none'");
    }

    private static void printLanAddresses(int port)
    {
        try
        {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements())
            {
                NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback() || network.isVirtual())
                {
                    continue;
                }
                Enumeration<InetAddress> addresses = network.getInetAddresses();
                while (addresses.hasMoreElements())
                {
                    InetAddress address = addresses.nextElement();
                    if (address.getAddress().length == 4 && !address.isLoopbackAddress())
                    {
                        System.out.println("Phone on the same Wi-Fi: http://"
                            + address.getHostAddress() + ":" + port);
                    }
                }
            }
        }
        catch (SocketException exception)
        {
            System.err.println("Could not list local network addresses: "
                + exception.getMessage());
        }
    }

    private static final class RequestTooLargeException extends IOException
    {
        private static final long serialVersionUID = 1L;
    }
}
