/*
 * Copyright (c) 2018-present The Aspectran Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.aspectran.aspectow.demo.jpetstore;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * HTTP stress tester for simulating concurrent JPetStore browsing and sign-on bursts,
 * same-session concurrent access, and post-burst responsiveness probing.
 *
 * <p>Created: 2026. 12. 22.</p>
 */
public class SignonStressTester {

    private static final String DEFAULT_BASE_URL = "http://localhost:8080/jpetstore";
    private static final int DEFAULT_TOTAL_CYCLES = 100;
    private static final int DEFAULT_CONCURRENCY = 40;
    private static final int DEFAULT_MONITOR_SECONDS = 15;
    private static final String DEFAULT_USERNAME = "j2ee";
    private static final String DEFAULT_PASSWORD = "j2ee";
    private static final String SIMULATED_CLIENT_IP = "106.221.192.86";

    public static void main(String[] args) throws Exception {
        String baseUrl = normalizeBaseUrl(args.length > 0 ? args[0] : DEFAULT_BASE_URL);
        int totalCycles = (args.length > 1 ? Integer.parseInt(args[1]) : DEFAULT_TOTAL_CYCLES);
        int concurrency = (args.length > 2 ? Integer.parseInt(args[2]) : DEFAULT_CONCURRENCY);
        int monitorSeconds = (args.length > 3 ? Integer.parseInt(args[3]) : DEFAULT_MONITOR_SECONDS);
        String username = (args.length > 4 ? args[4] : DEFAULT_USERNAME);
        String password = (args.length > 5 ? args[5] : DEFAULT_PASSWORD);

        System.out.println("=== Aspectow Demo JPetStore Signon Stress Test ===");
        System.out.printf("Target Base URL : %s%n", baseUrl);
        System.out.printf("Total Cycles    : %d (%d total requests: GET /, GET /account/signonForm, POST /account/signon)%n",
                totalCycles, totalCycles * 3);
        System.out.printf("Concurrency     : %d%n", concurrency);
        System.out.printf("Monitor Window  : %ds%n", monitorSeconds);
        System.out.printf("Credentials     : %s%n%n", username);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        String signonBody = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);

        List<String> authenticatedCookies = runBurstPhase(client, baseUrl, signonBody, totalCycles, concurrency);
        runSameSessionRacePhase(client, baseUrl, signonBody, Math.min(20, concurrency));
        runProbePhase(client, baseUrl, authenticatedCookies, monitorSeconds);

        System.out.println("\n=== Stress Test Completed ===");
    }

    private static List<String> runBurstPhase(
            HttpClient client, String baseUrl, String signonBody, int totalCycles, int concurrency)
            throws InterruptedException {
        System.out.println("[Phase 1] Running cookieless concurrent burst (GET /, GET /account/signonForm, POST /account/signon)...");

        Semaphore semaphore = new Semaphore(concurrency);
        PhaseStats homeStats = new PhaseStats();
        PhaseStats formStats = new PhaseStats();
        PhaseStats signonStats = new PhaseStats();
        List<String> authenticatedCookies = new CopyOnWriteArrayList<>();

        int totalTasks = totalCycles * 3;
        CountDownLatch latch = new CountDownLatch(totalTasks);
        long startTime = System.currentTimeMillis();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < totalCycles; i++) {
                executor.submit(() -> executeWithSemaphore(semaphore, latch, () -> {
                    long t0 = System.currentTimeMillis();
                    try {
                        HttpResponse<Void> res = sendGet(client, baseUrl, baseUrl + "/", null);
                        recordResult(homeStats, res.statusCode() >= 200 && res.statusCode() < 400, t0);
                    } catch (Exception e) {
                        recordResult(homeStats, false, t0);
                    }
                }));

                executor.submit(() -> executeWithSemaphore(semaphore, latch, () -> {
                    long t0 = System.currentTimeMillis();
                    try {
                        HttpResponse<Void> res = sendGet(client, baseUrl, baseUrl + "/account/signonForm", null);
                        recordResult(formStats, res.statusCode() >= 200 && res.statusCode() < 400, t0);
                    } catch (Exception e) {
                        recordResult(formStats, false, t0);
                    }
                }));

                executor.submit(() -> executeWithSemaphore(semaphore, latch, () -> {
                    long t0 = System.currentTimeMillis();
                    try {
                        HttpResponse<Void> res = sendSignon(client, baseUrl, signonBody, null);
                        boolean ok = isSignonSuccess(res);
                        recordResult(signonStats, ok, t0);
                        if (ok) {
                            String cookie = extractSessionCookie(res);
                            if (cookie != null) {
                                authenticatedCookies.add(cookie);
                            }
                        }
                    } catch (Exception e) {
                        recordResult(signonStats, false, t0);
                    }
                }));
            }
            latch.await();
        }

        long elapsed = System.currentTimeMillis() - startTime;
        System.out.printf("[Phase 1 Done] Total Elapsed: %dms | Authenticated Cookies: %d%n",
                elapsed, authenticatedCookies.size());
        printStats("GET /", homeStats);
        printStats("GET /account/signonForm", formStats);
        printStats("POST /account/signon", signonStats);
        System.out.println();

        return authenticatedCookies;
    }

    private static void runSameSessionRacePhase(
            HttpClient client, String baseUrl, String signonBody, int sessionCount)
            throws InterruptedException {
        System.out.printf("[Phase 2] Running same-session concurrent signon race (%d sessions x 4 concurrent requests)...%n",
                sessionCount);

        List<String> preCreatedCookies = new ArrayList<>(sessionCount);
        for (int i = 0; i < sessionCount; i++) {
            try {
                HttpResponse<Void> res = sendGet(client, baseUrl, baseUrl + "/cart/viewCart", null);
                String cookie = extractSessionCookie(res);
                if (cookie != null) {
                    preCreatedCookies.add(cookie);
                }
            } catch (Exception ignored) {
                // Skip failed setup request; reported via actual race count
            }
        }

        if (preCreatedCookies.isEmpty()) {
            System.out.println("  Skipped (no pre-created session cookies obtained)\n");
            return;
        }

        PhaseStats raceStats = new PhaseStats();
        int requestsPerSession = 4;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(preCreatedCookies.size() * requestsPerSession);
        long startTime = System.currentTimeMillis();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String cookie : preCreatedCookies) {
                for (int r = 0; r < requestsPerSession; r++) {
                    final boolean isSignon = (r % 2 == 0);
                    executor.submit(() -> {
                        try {
                            startGate.await();
                            long t0 = System.currentTimeMillis();
                            try {
                                if (isSignon) {
                                    HttpResponse<Void> res = sendSignon(client, baseUrl, signonBody, cookie);
                                    recordResult(raceStats, isSignonSuccess(res), t0);
                                } else {
                                    HttpResponse<Void> res = sendGet(client, baseUrl, baseUrl + "/", cookie);
                                    recordResult(raceStats, res.statusCode() >= 200 && res.statusCode() < 400, t0);
                                }
                            } catch (Exception e) {
                                recordResult(raceStats, false, t0);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            doneLatch.countDown();
                        }
                    });
                }
            }
            startGate.countDown();
            doneLatch.await();
        }

        long elapsed = System.currentTimeMillis() - startTime;
        System.out.printf("[Phase 2 Done] Elapsed: %dms | Sessions: %d%n", elapsed, preCreatedCookies.size());
        printStats("Same-Session Race", raceStats);
        System.out.println();
    }

    private static void runProbePhase(
            HttpClient client, String baseUrl, List<String> authenticatedCookies, int monitorSeconds)
            throws InterruptedException {
        if (monitorSeconds <= 0) {
            return;
        }
        System.out.printf("[Phase 3] Probing server responsiveness for %ds...%n", monitorSeconds);
        long endMonitor = System.currentTimeMillis() + (monitorSeconds * 1000L);
        int probeSeq = 0;
        while (System.currentTimeMillis() < endMonitor) {
            probeSeq++;
            long pStart = System.currentTimeMillis();
            int batchOk = 0;
            int batchFail = 0;
            long maxProbeLatency = 0;

            for (int b = 0; b < 5; b++) {
                long r0 = System.currentTimeMillis();
                try {
                    String cookie = null;
                    String url = baseUrl + "/";
                    if (b % 2 == 0 && !authenticatedCookies.isEmpty()) {
                        cookie = authenticatedCookies.get((probeSeq + b) % authenticatedCookies.size());
                        url = baseUrl + "/account/editAccountForm";
                    }
                    HttpResponse<Void> res = sendGet(client, baseUrl, url, cookie);
                    long lat = System.currentTimeMillis() - r0;
                    maxProbeLatency = Math.max(maxProbeLatency, lat);
                    if (res.statusCode() >= 200 && res.statusCode() < 400) {
                        batchOk++;
                    } else {
                        batchFail++;
                    }
                } catch (Exception e) {
                    long lat = System.currentTimeMillis() - r0;
                    maxProbeLatency = Math.max(maxProbeLatency, lat);
                    batchFail++;
                }
            }

            System.out.printf("  [+%02ds] Probe OK: %d/5 | Fail: %d | Max Latency: %4dms %s%n",
                    probeSeq, batchOk, batchFail, maxProbeLatency,
                    maxProbeLatency > 2000 ? "<-- WARNING: High Latency / Potential Lock!" : "");

            long sleepMs = 1000L - (System.currentTimeMillis() - pStart);
            if (sleepMs > 0) {
                TimeUnit.MILLISECONDS.sleep(sleepMs);
            }
        }
    }

    private static void executeWithSemaphore(Semaphore semaphore, CountDownLatch latch, Runnable action) {
        try {
            semaphore.acquire();
            action.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            semaphore.release();
            latch.countDown();
        }
    }

    private static HttpResponse<Void> sendGet(
            HttpClient client, String baseUrl, String url, String cookie) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "AspectowSignonStressTester/1.0")
                .header("X-Forwarded-For", SIMULATED_CLIENT_IP)
                .header("Referer", baseUrl + "/")
                .GET();
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.discarding());
    }

    private static HttpResponse<Void> sendSignon(
            HttpClient client, String baseUrl, String signonBody, String cookie) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + "/account/signon"))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "AspectowSignonStressTester/1.0")
                .header("X-Forwarded-For", SIMULATED_CLIENT_IP)
                .header("Referer", baseUrl + "/account/signonForm")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(signonBody));
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.discarding());
    }

    private static boolean isSignonSuccess(HttpResponse<?> response) {
        int status = response.statusCode();
        if (status < 200 || status >= 400) {
            return false;
        }
        String location = response.headers().firstValue("Location").orElse("");
        return !location.contains("retry=true");
    }

    private static void recordResult(PhaseStats stats, boolean ok, long startMs) {
        long latency = System.currentTimeMillis() - startMs;
        stats.totalLatencyMs.add(latency);
        stats.maxLatencyMs.accumulateAndGet(latency, Math::max);
        if (ok) {
            stats.ok.incrementAndGet();
        } else {
            stats.fail.incrementAndGet();
        }
    }

    private static void printStats(String label, PhaseStats stats) {
        int ok = stats.ok.get();
        int fail = stats.fail.get();
        int total = ok + fail;
        long avg = (total > 0 ? stats.totalLatencyMs.sum() / total : 0);
        System.out.printf("  %-26s | OK: %4d | Fail: %3d | Avg: %4dms | Max: %4dms%n",
                label, ok, fail, avg, stats.maxLatencyMs.get());
    }

    private static String extractSessionCookie(HttpResponse<?> response) {
        List<String> cookies = response.headers().allValues("Set-Cookie");
        for (String c : cookies) {
            int semi = c.indexOf(';');
            String pair = (semi > 0 ? c.substring(0, semi) : c).trim();
            if (pair.startsWith("JSESSIONID") || pair.contains("SESSION")) {
                return pair;
            }
        }
        return cookies.isEmpty() ? null : cookies.get(0).split(";")[0].trim();
    }

    private static String normalizeBaseUrl(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static final class PhaseStats {
        final AtomicInteger ok = new AtomicInteger();
        final AtomicInteger fail = new AtomicInteger();
        final LongAdder totalLatencyMs = new LongAdder();
        final AtomicLong maxLatencyMs = new AtomicLong();
    }

}
