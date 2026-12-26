package io.github.obelisk121.trimodel.provider;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.ProxySelector;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Shared HTTP JSON &amp; form transport supporting cooperative cancellation, system/IDE proxy detection,
 * bounded transient retry (`408`/`429`/`5xx`/socket drops), HTTP/2 -> HTTP/1.1 connection downgrade
 * self-healing, and clean error extraction across Linux, Windows, and macOS.
 */
public final class HttpTransport {

    private static final int MAX_ATTEMPTS = 3;
    private static final long[] DEFAULT_BACKOFF_MS = {350L, 900L};

    private static final HttpClient SHARED_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.getDefault())
            .build();

    private static final HttpClient HTTP_1_1_FALLBACK_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.getDefault())
            .build();

    public record HttpResult(int statusCode, String body, long latencyMs, boolean cancelled, String transportError) {
        public boolean is2xx() {
            return transportError == null && !cancelled && statusCode >= 200 && statusCode < 300;
        }
    }

    @FunctionalInterface
    public interface PostFunction {
        HttpResult post(
                String url,
                Map<String, String> headers,
                String jsonBody,
                int timeoutSeconds,
                BooleanSupplier isCancelled
        );
    }

    @FunctionalInterface
    public interface GetFunction {
        HttpResult get(
                String url,
                Map<String, String> headers,
                int timeoutSeconds,
                BooleanSupplier isCancelled
        );
    }

    private HttpTransport() {
    }

    public static boolean isSecureOrLoopbackEndpoint(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme();
            if ("https".equalsIgnoreCase(scheme)) {
                return uri.getHost() != null && !uri.getHost().isBlank();
            }
            if ("http".equalsIgnoreCase(scheme)) {
                return isLoopbackHost(uri.getHost());
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String h = host.trim();
        return "localhost".equalsIgnoreCase(h)
                || "127.0.0.1".equals(h)
                || "::1".equalsIgnoreCase(h)
                || "[::1]".equalsIgnoreCase(h);
    }

    public static HttpResult postJson(
            String url,
            Map<String, String> headers,
            String jsonBody,
            int timeoutSeconds,
            BooleanSupplier isCancelled
    ) {
        long startNanos = System.nanoTime();
        if (isCancelled != null && isCancelled.getAsBoolean()) {
            return new HttpResult(0, "", 0, true, "Cancelled before request started");
        }
        if (!isSecureOrLoopbackEndpoint(url)) {
            return new HttpResult(0, "", elapsedMs(startNanos), false,
                    "Refusing insecure non-HTTPS endpoint '" + url
                            + "' (HTTPS is required for all non-localhost API endpoints to protect credentials).");
        }

        try {
            String payload = jsonBody == null ? "" : jsonBody;
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(Math.max(5, timeoutSeconds)))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));

            applyHeaders(builder, headers);
            return executeWithSelfHealing(builder.build(), url, timeoutSeconds, isCancelled, startNanos);
        } catch (Exception e) {
            return new HttpResult(0, "", elapsedMs(startNanos), false,
                    "HTTP error calling " + url + ": " + e.getMessage());
        }
    }

    public static HttpResult postFormEncoded(
            String url,
            Map<String, String> headers,
            String formEncodedBody,
            int timeoutSeconds,
            BooleanSupplier isCancelled
    ) {
        long startNanos = System.nanoTime();
        if (isCancelled != null && isCancelled.getAsBoolean()) {
            return new HttpResult(0, "", 0, true, "Cancelled before request started");
        }
        if (!isSecureOrLoopbackEndpoint(url)) {
            return new HttpResult(0, "", elapsedMs(startNanos), false,
                    "Refusing insecure non-HTTPS endpoint '" + url
                            + "' (HTTPS is required for all non-localhost API endpoints to protect credentials).");
        }

        try {
            String payload = formEncodedBody == null ? "" : formEncodedBody;
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(Math.max(5, timeoutSeconds)))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));

            applyHeaders(builder, headers);
            return executeWithSelfHealing(builder.build(), url, timeoutSeconds, isCancelled, startNanos);
        } catch (Exception e) {
            return new HttpResult(0, "", elapsedMs(startNanos), false,
                    "HTTP error calling " + url + ": " + e.getMessage());
        }
    }

    public static HttpResult getJson(
            String url,
            Map<String, String> headers,
            int timeoutSeconds,
            BooleanSupplier isCancelled
    ) {
        long startNanos = System.nanoTime();
        if (isCancelled != null && isCancelled.getAsBoolean()) {
            return new HttpResult(0, "", 0, true, "Cancelled before request started");
        }
        if (!isSecureOrLoopbackEndpoint(url)) {
            return new HttpResult(0, "", elapsedMs(startNanos), false,
                    "Refusing insecure non-HTTPS endpoint '" + url
                            + "' (HTTPS is required for all non-localhost API endpoints to protect credentials).");
        }

        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(Math.max(5, timeoutSeconds)))
                    .header("Accept", "application/json")
                    .GET();

            applyHeaders(builder, headers);
            return executeWithSelfHealing(builder.build(), url, timeoutSeconds, isCancelled, startNanos);
        } catch (Exception e) {
            return new HttpResult(0, "", elapsedMs(startNanos), false,
                    "HTTP error calling " + url + ": " + e.getMessage());
        }
    }

    private static void applyHeaders(HttpRequest.Builder builder, Map<String, String> headers) {
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private record AttemptOutcome(
            HttpResult result,
            boolean retryable,
            boolean preferHttp11Fallback,
            long suggestedRetryDelayMs
    ) {
    }

    private static HttpResult executeWithSelfHealing(
            HttpRequest request,
            String url,
            int timeoutSeconds,
            BooleanSupplier isCancelled,
            long overallStartNanos
    ) {
        boolean forceHttp11 = false;
        HttpResult lastResult = null;

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                return new HttpResult(0, "", elapsedMs(overallStartNanos), true, "Request cancelled by user");
            }

            HttpClient client = forceHttp11 ? HTTP_1_1_FALLBACK_CLIENT : SHARED_CLIENT;
            AttemptOutcome outcome = executeSingleAttempt(
                    client, request, url, timeoutSeconds, isCancelled, overallStartNanos);
            lastResult = outcome.result();

            if (lastResult.is2xx() || lastResult.cancelled() || !outcome.retryable() || attempt + 1 >= MAX_ATTEMPTS) {
                return lastResult;
            }

            if (outcome.preferHttp11Fallback()) {
                forceHttp11 = true;
            }

            long defaultWait = DEFAULT_BACKOFF_MS[Math.min(attempt, DEFAULT_BACKOFF_MS.length - 1)];
            long waitMs = outcome.suggestedRetryDelayMs() > 0
                    ? Math.min(outcome.suggestedRetryDelayMs(), 2_500L)
                    : defaultWait;

            if (!sleepWithCancellation(waitMs, isCancelled)) {
                return new HttpResult(0, "", elapsedMs(overallStartNanos), true, "Request cancelled by user");
            }
        }

        return lastResult != null
                ? lastResult
                : new HttpResult(0, "", elapsedMs(overallStartNanos), false, "HTTP request failed: " + url);
    }

    private static AttemptOutcome executeSingleAttempt(
            HttpClient client,
            HttpRequest request,
            String url,
            int timeoutSeconds,
            BooleanSupplier isCancelled,
            long overallStartNanos
    ) {
        long attemptStartNanos = System.nanoTime();
        try {
            CompletableFuture<HttpResponse<String>> future =
                    client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            int effectiveTimeoutSec = Math.max(5, timeoutSeconds);
            long deadlineNanos = attemptStartNanos + TimeUnit.SECONDS.toNanos(effectiveTimeoutSec + 3L);
            while (true) {
                if (isCancelled != null && isCancelled.getAsBoolean()) {
                    future.cancel(true);
                    return new AttemptOutcome(
                            new HttpResult(0, "", elapsedMs(overallStartNanos), true, "Request cancelled by user"),
                            false,
                            false,
                            0L
                    );
                }
                if (System.nanoTime() > deadlineNanos) {
                    future.cancel(true);
                    // Only auto-retry short metadata/discovery timeouts (<= 20s) at transport layer;
                    // long generation timeouts are orchestrated by SelfHealingSupervisor.
                    boolean retryShortTimeout = timeoutSeconds <= 20;
                    return new AttemptOutcome(
                            new HttpResult(0, "", elapsedMs(overallStartNanos), false,
                                    "Request timed out after " + timeoutSeconds + "s"),
                            retryShortTimeout,
                            true,
                            0L
                    );
                }
                try {
                    HttpResponse<String> response = future.get(120, TimeUnit.MILLISECONDS);
                    int status = response.statusCode();
                    HttpResult res = new HttpResult(
                            status, response.body(), elapsedMs(overallStartNanos), false, null);
                    boolean retryableStatus = isRetryableHttpStatus(status);
                    boolean preferHttp11 = (status == 502 || status == 503 || status == 504);
                    long retryAfterMs = retryableStatus ? parseRetryAfterMillis(response) : 0L;
                    return new AttemptOutcome(res, retryableStatus, preferHttp11, retryAfterMs);
                } catch (TimeoutException ignored) {
                    // Continue polling cancellation & deadline
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new AttemptOutcome(
                    new HttpResult(0, "", elapsedMs(overallStartNanos), true, "Request interrupted"),
                    false,
                    false,
                    0L
            );
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            boolean retryableNet = isTransientNetworkException(cause);
            return new AttemptOutcome(
                    new HttpResult(0, "", elapsedMs(overallStartNanos), false,
                            "Network error calling " + url + ": " + cause.getMessage()),
                    retryableNet,
                    true,
                    0L
            );
        } catch (Exception e) {
            boolean retryableNet = isTransientNetworkException(e);
            return new AttemptOutcome(
                    new HttpResult(0, "", elapsedMs(overallStartNanos), false,
                            "HTTP error calling " + url + ": " + e.getMessage()),
                    retryableNet,
                    true,
                    0L
            );
        }
    }

    public static boolean isRetryableHttpStatus(int statusCode) {
        return statusCode == 408
                || statusCode == 425
                || statusCode == 429
                || statusCode == 500
                || statusCode == 502
                || statusCode == 503
                || statusCode == 504
                || statusCode == 529;
    }

    private static boolean isTransientNetworkException(Throwable t) {
        if (t == null) {
            return false;
        }
        if (t instanceof EOFException || t instanceof ConnectException || t instanceof SocketException) {
            return true;
        }
        if (t instanceof IOException) {
            String msg = (t.getMessage() == null ? "" : t.getMessage()).toLowerCase(Locale.ROOT);
            // Do not retry permanent TLS certificate / unknown host errors unless transient socket reset
            if (msg.contains("pkix path") || msg.contains("certificate") || msg.contains("unrecognized_name")) {
                return false;
            }
            return true;
        }
        return isTransientNetworkException(t.getCause());
    }

    private static long parseRetryAfterMillis(HttpResponse<?> response) {
        Optional<String> header = response.headers().firstValue("Retry-After");
        if (header.isEmpty()) {
            return 0L;
        }
        try {
            double seconds = Double.parseDouble(header.get().trim());
            if (seconds > 0 && seconds <= 60) {
                return Math.round(seconds * 1000.0);
            }
        } catch (NumberFormatException ignored) {
        }
        return 0L;
    }

    private static boolean sleepWithCancellation(long millis, BooleanSupplier isCancelled) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < deadline) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                return false;
            }
            try {
                Thread.sleep(45);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return isCancelled == null || !isCancelled.getAsBoolean();
    }

    public static String extractErrorDetail(int statusCode, String body) {
        String prefix = "HTTP " + statusCode;
        if (body == null || body.isBlank()) {
            return prefix + " (empty response body)";
        }
        try {
            JsonElement parsed = JsonParser.parseString(body);
            if (parsed.isJsonArray() && !parsed.getAsJsonArray().isEmpty()) {
                JsonElement first = parsed.getAsJsonArray().get(0);
                if (first.isJsonObject()) {
                    parsed = first;
                }
            }
            if (parsed.isJsonObject()) {
                JsonObject obj = parsed.getAsJsonObject();
                if (obj.has("error")) {
                    JsonElement err = obj.get("error");
                    if (err.isJsonObject()) {
                        JsonObject errObj = err.getAsJsonObject();
                        String msg = getString(errObj, "message");
                        String type = getString(errObj, "type");
                        String status = getString(errObj, "status");
                        String code = !type.isBlank() ? type : status;
                        if (!msg.isBlank()) {
                            return code.isBlank() ? prefix + ": " + msg : prefix + " (" + code + "): " + msg;
                        }
                    } else if (err.isJsonPrimitive()) {
                        return prefix + ": " + err.getAsString();
                    }
                }
                String directMessage = getString(obj, "message");
                if (!directMessage.isBlank()) {
                    return prefix + ": " + directMessage;
                }
            }
        } catch (Exception ignored) {
            // Fall back to raw snippet
        }
        String compact = body.replaceAll("\\s+", " ").trim();
        if (compact.length() > 400) {
            compact = compact.substring(0, 400) + "...";
        }
        return prefix + ": " + compact;
    }

    public static String getString(JsonObject obj, String field) {
        if (obj == null || !obj.has(field) || obj.get(field).isJsonNull()) {
            return "";
        }
        try {
            return obj.get(field).getAsString();
        } catch (Exception e) {
            return "";
        }
    }

    public static long getLong(JsonObject obj, String field) {
        if (obj == null || !obj.has(field) || obj.get(field).isJsonNull()) {
            return 0L;
        }
        try {
            return obj.get(field).getAsLong();
        } catch (Exception e) {
            return 0L;
        }
    }

    private static long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
