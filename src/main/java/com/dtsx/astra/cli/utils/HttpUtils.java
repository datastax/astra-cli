package com.dtsx.astra.cli.utils;

import lombok.Cleanup;
import lombok.SneakyThrows;
import lombok.experimental.UtilityClass;
import lombok.val;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

@UtilityClass
public class HttpUtils {
    @SneakyThrows
    public static HttpResponse<String> GET(String url, UnaryOperator<HttpClient.Builder> clientBuilderFn, UnaryOperator<HttpRequest.Builder> reqBuilderFn) {
        try {
            @Cleanup val client = clientBuilderFn.apply(
                HttpClient.newBuilder()
                    .followRedirects(Redirect.NORMAL)
                    .version(Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(20))
            ).build();

            val request = reqBuilderFn.apply(
                HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .GET()
            ).build();

            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    /**
     * Unlike {@link #GET}, redirects are not followed, so a body is never replayed anywhere the caller did not name.
     */
    public static HttpResponse<String> POST(String url, String body, UnaryOperator<HttpClient.Builder> clientBuilderFn, UnaryOperator<HttpRequest.Builder> reqBuilderFn) throws IOException, InterruptedException {
        try {
            @Cleanup val client = clientBuilderFn.apply(
                HttpClient.newBuilder()
                    .version(Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(20))
            ).build();

            val request = reqBuilderFn.apply(
                HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
            ).build();

            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    /** POSTs the parameters as an {@code application/x-www-form-urlencoded} body; see {@link #POST}. */
    public static HttpResponse<String> POST_FORM(String url, List<Map.Entry<String, String>> form, UnaryOperator<HttpClient.Builder> clientBuilderFn, UnaryOperator<HttpRequest.Builder> reqBuilderFn) throws IOException, InterruptedException {
        return POST(url, formEncode(form), clientBuilderFn, (r) -> reqBuilderFn.apply(r.header("Content-Type", "application/x-www-form-urlencoded")));
    }

    /** {@code k=v&k=v}, with keys and values URL-encoded. A key may repeat. */
    public static String formEncode(List<Map.Entry<String, String>> params) {
        return params.stream()
            .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    }

    /** The inverse of {@link #formEncode}: the decoded parameters of a form body or query string. When a key repeats, the first value wins. */
    public static Map<String, String> formDecode(String encoded) {
        val result = new HashMap<String, String>();

        if (encoded == null || encoded.isBlank()) {
            return result;
        }
        for (val pair : encoded.split("&")) {
            val kv = pair.split("=", 2);

            if (kv.length == 2) {
                result.putIfAbsent(
                    URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(kv[1], StandardCharsets.UTF_8)
                );
            }
        }
        return result;
    }
}
