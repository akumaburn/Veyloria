package com.eonmux.chatllm.comfyui;

import com.eonmux.chatllm.config.AppConfig;
import io.smallrye.mutiny.Uni;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClientOptions;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.ext.web.client.WebClient;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@ApplicationScoped
@Slf4j
public class ComfyUIClient {

    private final Vertx vertx;
    private final AppConfig config;
    private WebClient client;
    private final String baseUrl;
    // Scheduler for onTimeout(...).on(scheduler) — the Mutiny request wrapper
    // exposes no per-request send timeout, so request hangs are capped at the
    // Uni level (Mutiny 3: onTimeout(Duration).on(ScheduledExecutorService)).
    private final ScheduledExecutorService timeoutPool =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "comfyui-timeout");
            t.setDaemon(true);
            return t;
        });

    @Inject
    public ComfyUIClient(Vertx vertx, AppConfig config) {
        this.vertx = vertx;
        this.config = config;
        this.baseUrl = "http://" + config.getComfyuiHost() + ":" + config.getComfyuiPort();
        // Idle timeout is in milliseconds. 30s keeps pooled connections
        // alive across the 2s poll cycle without holding sockets open
        // indefinitely while the peer idles between renders.
        this.client = WebClient.create(vertx, new WebClientOptions()
            .setDefaultHost(config.getComfyuiHost())
            .setDefaultPort(config.getComfyuiPort())
            .setConnectTimeout(10000)
            .setIdleTimeout(30000));
    }

    // Default constructor for CDI proxying.
    protected ComfyUIClient() {
        this.vertx = null;
        this.config = null;
        this.baseUrl = null;
    }

    public Uni<String> queuePrompt(JsonObject workflow) {
        String clientId = UUID.randomUUID().toString();
        JsonObject body = new JsonObject()
            .put("prompt", workflow)
            .put("client_id", clientId);

        // A hung /prompt must fail, not block: the queue manager holds the
        // job in its single active slot for the life of the request, so an
        // unbounded submit would stall the whole pipeline.
        return capTimeout(client.post("/prompt").sendJson(body), 120)
            .map(response -> {
                if (response.statusCode() == 200) {
                    return response.bodyAsJsonObject().getString("prompt_id");
                }
                throw new RuntimeException("ComfyUI queue failed: " + response.statusCode() + " " + response.bodyAsString());
            });
    }

    public Uni<JsonObject> getProgress(String promptId) {
        // Bounded like queuePrompt so a hung poll cannot stall the sweep.
        // A 404 means ComfyUI has no record of the prompt (evicted, or the
        // id was never accepted) — it will never appear, so surface it as a
        // failure. The sweep's consecutive-error threshold then fails the
        // job in seconds with a clear reason instead of polling an empty
        // entry until the 10-minute iteration cap.
        return capTimeout(client.get("/history/" + promptId).send(), 30)
            .map(response -> {
                if (response.statusCode() == 200) {
                    JsonObject history = response.bodyAsJsonObject();
                    return history.getJsonObject(promptId, new JsonObject());
                }
                if (response.statusCode() == 404) {
                    throw new RuntimeException("ComfyUI history has no prompt " + promptId + " (evicted or unknown)");
                }
                return new JsonObject();
            });
    }

    /**
     * Real per-step render progress from ComfyUI's /prompt/{id}/progress
     * endpoint: {@code value} is the current KSampler step, {@code value_full}
     * the total. While the prompt is still waiting in ComfyUI's own queue the
     * value is 0 with status "in_queue". Returns null when no progress data
     * is available (404 once the prompt finished or was evicted, non-200, or
     * a malformed body) — callers must treat null as "no data", not an error.
     */
    public Uni<JsonObject> getStepProgress(String promptId) {
        return capTimeout(client.get("/prompt/" + promptId + "/progress").send(), 10)
            .map(response -> {
                if (response.statusCode() != 200) return null;
                JsonObject body = response.bodyAsJsonObject();
                if (body == null || !body.containsKey("value") || !body.containsKey("value_full")) return null;
                return body;
            })
            .onFailure().recoverWithItem(err -> null);
    }

    /** Base URL of the ComfyUI peer, e.g. {@code http://host:8188}. */
    public String getBaseUrl() {
        return baseUrl;
    }

    /**
     * The {@code /view} URLs of every image in a {@code /history/{id}} entry's
     * {@code outputs}, in node order. Empty when the entry has no images
     * (still running, or the render errored).
     */
    public static List<String> outputImageUrls(String baseUrl, JsonObject historyEntry) {
        List<String> images = new ArrayList<>();
        if (historyEntry == null) return images;
        JsonObject outputs = historyEntry.getJsonObject("outputs", new JsonObject());
        for (String nodeId : outputs.fieldNames()) {
            if (!(outputs.getValue(nodeId) instanceof JsonObject nodeOutput)) continue;
            JsonArray imgs = nodeOutput.getJsonArray("images", new JsonArray());
            for (int i = 0; i < imgs.size(); i++) {
                JsonObject img = imgs.getJsonObject(i);
                String filename = img.getString("filename");
                if (filename == null || filename.isEmpty()) continue;
                String subfolder = img.getString("subfolder", "");
                String type = img.getString("type", "output");
                images.add(baseUrl + "/view?filename=" + filename
                    + "&subfolder=" + subfolder + "&type=" + type);
            }
        }
        return images;
    }

    /**
     * Stop a prompt on the peer: interrupt it when it is the one executing,
     * otherwise delete it from ComfyUI's pending queue. A prompt that already
     * finished is left alone. The interrupt names the prompt id, so a build
     * that supports targeted interrupts never stops another client's render.
     */
    public Uni<Void> cancelPrompt(String promptId) {
        return capTimeout(client.get("/queue").send(), 10)
            .chain(response -> {
                if (response.statusCode() != 200) {
                    throw new RuntimeException("ComfyUI /queue returned " + response.statusCode());
                }
                JsonObject queue = response.bodyAsJsonObject();
                if (queueContains(queue.getJsonArray("queue_running"), promptId)) {
                    return capTimeout(client.post("/interrupt")
                        .sendJson(new JsonObject().put("prompt_id", promptId)), 10).replaceWithVoid();
                }
                if (queueContains(queue.getJsonArray("queue_pending"), promptId)) {
                    return capTimeout(client.post("/queue")
                        .sendJson(new JsonObject().put("delete", new JsonArray().add(promptId))), 10).replaceWithVoid();
                }
                return Uni.createFrom().voidItem();
            });
    }

    /** True when a /queue list ({@code [number, promptId, ...]} entries) holds the prompt. */
    static boolean queueContains(JsonArray entries, String promptId) {
        if (entries == null || promptId == null) return false;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.getValue(i) instanceof JsonArray entry
                    && entry.size() > 1 && promptId.equals(entry.getValue(1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Upload a reference image into ComfyUI's input directory and return the
     * server-side file name for use in a LoadImage node.
     */
    public Uni<String> uploadImage(String filename, byte[] data, String subfolder) {
        // The mutiny web client has no multipart helper, so the form body is
        // assembled by hand: two text fields plus the image file part.
        // Every part is: boundary, headers, blank line, value, CRLF — the
        // final CRLF is mandatory even for empty values, otherwise the next
        // boundary line is parsed as part content and ComfyUI 500s.
        String folder = subfolder == null ? "" : subfolder;
        String boundary = "----veyloria" + java.util.UUID.randomUUID().toString().replace("-", "");
        java.nio.charset.Charset utf8 = java.nio.charset.StandardCharsets.UTF_8;
        Buffer coreBody = Buffer.buffer();
        java.util.function.BiConsumer<String, String> part = (headers, value) -> coreBody
            .appendBytes(("--" + boundary + "\r\n" + headers + "\r\n\r\n" + value + "\r\n").getBytes(utf8));
        part.accept("Content-Disposition: form-data; name=\"subfolder\"", folder);
        part.accept("Content-Disposition: form-data; name=\"type\"", "input");
        coreBody
            .appendBytes(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(utf8))
            .appendBuffer(Buffer.buffer(data))
            .appendBytes(("\r\n--" + boundary + "--\r\n").getBytes(utf8));

        return client.post("/upload/image")
            .addQueryParam("subfolder", folder)
            .addQueryParam("type", "input")
            .putHeader("Content-Type", "multipart/form-data; boundary=" + boundary)
            .sendBuffer(io.vertx.mutiny.core.buffer.Buffer.buffer(coreBody.getBytes()))
            .map(response -> {
                if (response.statusCode() == 200) {
                    return response.bodyAsJsonObject().getString("name");
                }
                throw new RuntimeException("ComfyUI upload failed: " + response.statusCode() + " " + response.bodyAsString());
            });
    }

    /**
     * Download an image (typically a {@code /view?filename=...} output URL
     * from {@link #outputImageUrls}) and return its raw bytes. Used to pull
     * finished sheets back for reference-crop derivation.
     */
    public Uni<io.vertx.mutiny.core.buffer.Buffer> downloadImage(String absoluteUrl) {
        return client.requestAbs(io.vertx.core.http.HttpMethod.GET, absoluteUrl)
            .send()
            .map(response -> {
                if (response.statusCode() == 200) {
                    return response.bodyAsBuffer();
                }
                throw new RuntimeException("Image download failed: " + response.statusCode());
            });
    }

    public Uni<JsonObject> getSystemStats() {
        return client.get("/system_stats")
            .send()
            .map(response -> {
                if (response.statusCode() == 200) {
                    return response.bodyAsJsonObject();
                }
                return new JsonObject().put("error", "ComfyUI unreachable");
            })
            .onFailure().recoverWithItem(err -> new JsonObject().put("error", err.getMessage()));
    }

    public Uni<List<String>> getAvailableModels() {
        return client.get("/object_info/CheckpointLoaderSimple")
            .send()
            .map(response -> {
                List<String> models = new ArrayList<>();
                if (response.statusCode() == 200) {
                    try {
                        JsonArray ckpts = response.bodyAsJsonObject()
                            .getJsonObject("CheckpointLoaderSimple")
                            .getJsonObject("input")
                            .getJsonObject("required")
                            .getJsonArray("ckpt_name")
                            .getJsonArray(0);
                        for (int i = 0; i < ckpts.size(); i++) {
                            models.add(ckpts.getString(i));
                        }
                    } catch (Exception e) {
                        log.warn("Failed to parse checkpoint models: {}", e.getMessage());
                    }
                }
                return models;
            })
            .onFailure().recoverWithItem(err -> new ArrayList<>());
    }

    public Uni<List<String>> getAvailableLoras() {
        return client.get("/object_info/LoraLoader")
            .send()
            .map(response -> {
                List<String> loras = new ArrayList<>();
                if (response.statusCode() == 200) {
                    try {
                        JsonArray loraNames = response.bodyAsJsonObject()
                            .getJsonObject("LoraLoader")
                            .getJsonObject("input")
                            .getJsonObject("required")
                            .getJsonArray("lora_name")
                            .getJsonArray(0);
                        for (int i = 0; i < loraNames.size(); i++) {
                            loras.add(loraNames.getString(i));
                        }
                    } catch (Exception e) {
                        log.warn("Failed to parse LoRA list: {}", e.getMessage());
                    }
                }
                return loras;
            })
            .onFailure().recoverWithItem(err -> new ArrayList<>());
    }

    public Uni<Boolean> isConnected() {
        return getSystemStats()
            .map(stats -> !stats.containsKey("error"));
    }

    public void close() {
        if (client != null) client.close();
        timeoutPool.shutdownNow();
    }

    /**
     * Fails the source Uni after {@code seconds} without a terminal event.
     * This Mutiny build's {@code Uni} interface exposes no timeout operator,
     * so the (public) {@code UniOnTimeout} group is constructed directly.
     */
    private <T> Uni<T> capTimeout(Uni<T> source, long seconds) {
        return new io.smallrye.mutiny.groups.UniOnTimeout<>(source,
            Duration.ofSeconds(seconds), timeoutPool).fail();
    }

    @PreDestroy
    void destroy() {
        // Ensure the WebClient is released on application shutdown.
        close();
    }
}
