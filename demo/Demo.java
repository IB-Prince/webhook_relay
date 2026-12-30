import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Plays both outside roles: the service that sends webhooks, and the service that receives them from the relay. */
public class Demo {

    static final String RELAY = System.getenv("RELAY_URL");
    static final String ADMIN = "Basic " + Base64.getEncoder()
        .encodeToString(("admin:" + System.getenv("RELAY_ADMIN_PASSWORD")).getBytes());
    static final HttpClient http = HttpClient.newHttpClient();

    static final Map<String, byte[]> secrets = new ConcurrentHashMap<>(); // by receiver path
    static final Map<String, Integer> requests = new ConcurrentHashMap<>(); // by receiver path
    static final Map<String, Boolean> handled = new ConcurrentHashMap<>(); // webhook-ids already processed

    record Source(String id, byte[] secret) {
    }

    public static void main(String[] args) throws Exception {
        HttpServer receiver = HttpServer.create(new InetSocketAddress(9000), 0);
        receiver.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        receiver.createContext("/", Demo::receive);
        receiver.start();

        Source healthy = createSource("Healthy shop", "/healthy");
        Source flaky = createSource("Flaky shop", "/flaky");
        Source broken = createSource("Broken shop", "/broken");

        String body = "{\"type\":\"order.paid\",\"amountMinor\":4200,\"currency\":\"EUR\"}";
        say("1. A normal event", send(healthy, "order_1", body, body));
        say("2. The same event again", send(healthy, "order_1", body, body));
        say("3. An event changed after signing", send(healthy, "order_2", body, body.replace("4200", "1")));
        say("4. An event whose receiver fails twice, then recovers", send(flaky, "order_3", body, body));
        say("5. An event whose receiver fails 8 times", send(broken, "order_4", body, body));
        System.out.println("\nEvent 5 becomes a dead letter in about a minute. Its receiver works from then on, so\n"
                + "open the dashboard, choose Dead letters and press Replay.\n");
        Thread.currentThread().join(); // keep receiving until the demo is stopped
    }

    /** What every receiver should do: check the signature, then ignore a webhook-id it has already handled. */
    static void receive(HttpExchange exchange) {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            byte[] body = exchange.getRequestBody().readAllBytes();
            String id = exchange.getRequestHeaders().getFirst("webhook-id");
            String timestamp = exchange.getRequestHeaders().getFirst("webhook-timestamp");
            String signature = exchange.getRequestHeaders().getFirst("webhook-signature");
            boolean fresh = Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)) <= 300;
            if (!fresh || !MessageDigest.isEqual(sign(secrets.get(path), id, timestamp, body).getBytes(),
                    signature.getBytes())) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            int request = requests.merge(path, 1, Integer::sum);
            boolean fails = path.equals("/flaky") && request <= 2 || path.equals("/broken") && request <= 8;
            String result = fails ? "answering 503"
                    : handled.putIfAbsent(path + id, true) == null ? "handled" : "already handled, ignored";
            System.out.println("   receiver " + path + " got " + id + ", request " + request + ": " + result);
            exchange.sendResponseHeaders(fails ? 503 : 200, -1);
        }
        catch (Exception ex) {
            System.out.println("   receiver error: " + ex);
        }
    }

    static Source createSource(String name, String path) throws Exception {
        String source = admin("/api/sources", "{\"name\":\"" + name + "\"}");
        String id = field(source, "id");
        String destination = admin("/api/sources/" + id + "/destinations",
                "{\"url\":\"http://demo:9000" + path + "\"}");
        secrets.put(path, secretOf(destination)); // checks what the relay sends; the source's secret signs what we send
        return new Source(id, secretOf(source));
    }

    static byte[] secretOf(String created) {
        return Base64.getDecoder().decode(field(created, "signingSecret").substring("whsec_".length()));
    }

    static String send(Source source, String id, String signedBody, String sentBody) throws Exception {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        var response = http.send(HttpRequest.newBuilder(URI.create(RELAY + "/ingest/" + source.id()))
            .header("content-type", "application/json")
            .header("webhook-id", id)
            .header("webhook-timestamp", timestamp)
            .header("webhook-signature", sign(source.secret(), id, timestamp, signedBody.getBytes()))
            .POST(HttpRequest.BodyPublishers.ofString(sentBody))
            .build(), BodyHandlers.ofString());
        return response.statusCode() + " " + response.body();
    }

    static String admin(String path, String json) throws Exception {
        var response = http.send(HttpRequest.newBuilder(URI.create(RELAY + path))
            .header("authorization", ADMIN)
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build(), BodyHandlers.ofString());
        if (response.statusCode() != 201) {
            throw new IllegalStateException(path + " answered " + response.statusCode() + " " + response.body());
        }
        return response.body();
    }

    static String sign(byte[] secret, String id, String timestamp, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        mac.update((id + "." + timestamp + ".").getBytes());
        return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(body));
    }

    static String field(String json, String name) {
        var matcher = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(json);
        if (!matcher.find()) {
            throw new IllegalStateException("No " + name + " in the response");
        }
        return matcher.group(1);
    }

    static void say(String title, String result) {
        System.out.println(title + "\n   relay answered " + result);
    }

}
