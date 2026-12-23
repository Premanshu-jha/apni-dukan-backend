package in.apnidukan.common.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * An answer within a time, all of it. HttpRequest's own timeout ends once the headers are there: a body that stops in the
 * middle would hold the caller's thread for ever.
 */
public final class WholeAnswer {

    /** Over the request's own timeout, so that one ends an answer that never began. */
    public static final Duration LONGER = Duration.ofSeconds(5);

    private WholeAnswer() {
    }

    /** @throws HttpTimeoutException after {@code most}; the connection is given up */
    public static HttpResponse<String> of(HttpClient http, HttpRequest request, Duration most)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<String>> answer = http.sendAsync(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            return answer.get(most.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            answer.cancel(true);
            throw new HttpTimeoutException("the answer stopped in the middle");
        } catch (InterruptedException e) {
            answer.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException(e.getCause());
        }
    }
}
