package com.yagay.yplugins.yentrycleaner;

import com.yagay.common.services.hosted.YHostedServices;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Bounded YCommon-only client for privileged capabilities implemented by YPlugs host. */
public final class HostCapabilityClient {
    public static final String TOPIC = "yplugs.capability";
    public static final String SCOPE = "yplugs.capability";
    public static final long CACHE_BYTES = 4L * 1024 * 1024;
    public static final int CACHE_ENTRIES = 64;
    private static final long REVISION = 0L;
    private static final long TIMEOUT_MS = 35_000L;

    private HostCapabilityClient() { }

    public static JSONObject call(YHostedServices services, String pluginId, String code, JSONObject args) {
        if (!services.capabilityGranted("host_events")) return error("CAPABILITY_DENIED", "host_events not granted");
        String id = pluginId + "-" + System.nanoTime();
        try {
            JSONObject request = new JSONObject()
                    .put("id", id)
                    .put("ts", System.currentTimeMillis())
                    .put("args", args);
            var cache = services.cache(pluginId, CACHE_BYTES, CACHE_ENTRIES);
            cache.put(SCOPE, REVISION, "request", request.toString().getBytes(StandardCharsets.UTF_8), 60_000L);
            CountDownLatch latch = new CountDownLatch(1);
            var subscription = services.events().subscribe(TOPIC, event -> {
                if ((code + ".done").equals(event.code())) latch.countDown();
            });
            try {
                services.events().publish(pluginId, TOPIC, code);
                if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) return error("TIMEOUT", "host did not respond");
            } finally {
                subscription.close();
            }
            byte[] raw = cache.get(SCOPE, REVISION, "response");
            if (raw == null) return error("NO_RESPONSE", "host response missing");
            JSONObject response = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            if (!id.equals(response.optString("id"))) return error("STALE_RESPONSE", "response id mismatch");
            return response;
        } catch (Exception e) {
            return error("CLIENT_ERROR", e.getClass().getSimpleName());
        }
    }

    private static JSONObject error(String status, String reason) {
        try {
            return new JSONObject().put("ok", false).put("status", status).put("reason", reason);
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
