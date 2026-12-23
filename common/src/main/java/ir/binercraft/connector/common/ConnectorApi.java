package ir.binercraft.connector.common;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class ConnectorApi {
    private final String baseUrl;
    private final String apiKey;
    private final HttpClient client;

    public ConnectorApi(String baseUrl, String apiKey) {
        this.baseUrl = stripSlash(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static String stripSlash(String value) {
        String result = value == null ? "" : value.trim();
        while (result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }

    public JsonObject post(String path, JsonObject body) throws IOException, InterruptedException {
        if (baseUrl.isBlank() || apiKey.isBlank()) throw new IOException("BinerConnector API URL/key is not configured.");
        String safePath = path.startsWith("/") ? path : "/" + path;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + safePath))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("X-BinerConnector-Key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body.toString()))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        String responseBody = response.body() == null ? "" : response.body();
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String message = responseBody.length() > 350 ? responseBody.substring(0, 350) : responseBody;
            throw new IOException("BinerCraft API returned HTTP " + response.statusCode() + ": " + message);
        }
        if (responseBody.isBlank()) return new JsonObject();
        try {
            var parsed = JsonParser.parseString(responseBody);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException exception) {
            throw new IOException("BinerCraft API returned invalid JSON.", exception);
        }
    }
}